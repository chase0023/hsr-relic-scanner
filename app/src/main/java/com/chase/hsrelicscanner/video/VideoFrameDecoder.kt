package com.chase.hsrelicscanner.video

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.media.Image
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import java.io.IOException
import java.nio.ByteBuffer

class VideoInputException(message: String, cause: Throwable? = null) : Exception(message, cause)

data class VideoInfo(
    val displayName: String,
    val sizeBytes: Long?,
    val durationUs: Long,
    val width: Int,
    val height: Int,
    val rotationDegrees: Int,
) {
    val displayWidth: Int get() = displaySize(width, height, rotationDegrees).first
    val displayHeight: Int get() = displaySize(width, height, rotationDegrees).second
}

/**
 * Decodes a video through MediaExtractor + MediaCodec and hands every decoded frame
 * to a callback as an android.media.Image. No frame is written to disk here.
 */
class VideoFrameDecoder(context: Context) {
    private val appContext = context.applicationContext

    fun readInfo(uri: Uri): VideoInfo {
        var name = "Selected recording"
        var size: Long? = null
        try {
            appContext.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIndex >= 0 && !cursor.isNull(nameIndex)) name = cursor.getString(nameIndex)
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
                }
            }
        } catch (_: Exception) {
            // File metadata is nice to have; decoding still works through the URI.
        }

        openSource(uri).use { source ->
            val format = source.videoFormat
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                format.getLong(MediaFormat.KEY_DURATION)
            } else {
                0L
            }
            return VideoInfo(
                displayName = name,
                sizeBytes = size,
                durationUs = durationUs,
                width = format.getInteger(MediaFormat.KEY_WIDTH),
                height = format.getInteger(MediaFormat.KEY_HEIGHT),
                rotationDegrees = readRotation(format),
            )
        }
    }

    /**
     * Decode all video frames in presentation order. The [onFrame] callback runs on the
     * calling thread and must not retain [Image] after returning. Returning normally
     * continues; throwing cancels decoding.
     */
    fun decode(uri: Uri, onFrame: (ptsUs: Long, image: Image) -> Unit) {
        openSource(uri).use { source ->
            val codec = try {
                MediaCodec.createDecoderByType(source.mime)
            } catch (e: Exception) {
                throw VideoInputException(
                    "This phone has no decoder for ${source.mime}. Try a standard screen recording.",
                    e,
                )
            }

            try {
                codec.configure(source.videoFormat, null, null, 0)
                codec.start()

                val bufferInfo = MediaCodec.BufferInfo()
                var inputDone = false
                var outputDone = false
                var framesDelivered = 0

                while (!outputDone) {
                    if (!inputDone) {
                        val inputIndex = codec.dequeueInputBuffer(10_000L)
                        if (inputIndex >= 0) {
                            val inputBuffer: ByteBuffer = codec.getInputBuffer(inputIndex)
                                ?: throw VideoInputException("The decoder returned no input buffer.")
                            inputBuffer.clear()
                            val sampleSize = source.extractor.readSampleData(inputBuffer, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(
                                    inputIndex,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                inputDone = true
                            } else {
                                val pts = source.extractor.sampleTime
                                codec.queueInputBuffer(inputIndex, 0, sampleSize, pts, 0)
                                source.extractor.advance()
                            }
                        }
                    }

                    val outputIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                    when {
                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            // Output dimensions/stride are read from each Image's cropRect.
                        }

                        outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            // Keep pumping input on the next iteration.
                        }

                        outputIndex >= 0 -> {
                            val endOfStream =
                                bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            if (bufferInfo.size > 0 || endOfStream) {
                                val image = try {
                                    codec.getOutputImage(outputIndex)
                                } catch (e: Exception) {
                                    throw VideoInputException(
                                        "The decoder could not expose YUV frame data on this phone.",
                                        e,
                                    )
                                }
                                if (image != null) {
                                    onFrame(bufferInfo.presentationTimeUs, image)
                                    framesDelivered++
                                } else if (!endOfStream) {
                                    val format = try {
                                        codec.outputFormat
                                    } catch (_: Exception) {
                                        null
                                    }
                                    val color = format?.getInteger(MediaFormat.KEY_COLOR_FORMAT)
                                    throw VideoInputException(
                                        "This video's decoder did not return YUV frames " +
                                            "(color format $color). Try recording with the phone's " +
                                            "standard screen recorder.",
                                    )
                                }
                            }
                            codec.releaseOutputBuffer(outputIndex, false)
                            if (endOfStream) outputDone = true
                        }
                    }
                }

                if (framesDelivered == 0) {
                    throw VideoInputException(
                        "No video frames could be decoded from this recording.",
                    )
                }
            } finally {
                try {
                    codec.stop()
                } catch (_: Exception) {
                }
                codec.release()
            }
        }
    }

    private class Source(
        val afd: AssetFileDescriptor,
        val extractor: MediaExtractor,
        val format: MediaFormat,
        val mime: String,
    ) : AutoCloseable {
        val videoFormat: MediaFormat get() = format
        override fun close() {
            try {
                extractor.release()
            } finally {
                try {
                    afd.close()
                } catch (_: IOException) {
                }
            }
        }
    }

    private fun openSource(uri: Uri): Source {
        val afd = try {
            appContext.contentResolver.openAssetFileDescriptor(uri, "r")
                ?: throw VideoInputException("The selected video could not be opened.")
        } catch (e: SecurityException) {
            throw VideoInputException(
                "The app no longer has permission to read that video. Pick it again.",
                e,
            )
        } catch (e: IOException) {
            throw VideoInputException("The selected video could not be opened.", e)
        }

        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            var trackIndex = -1
            var format: MediaFormat? = null
            var mime: String? = null
            for (i in 0 until extractor.trackCount) {
                val candidate = extractor.getTrackFormat(i)
                val candidateMime = candidate.getString(MediaFormat.KEY_MIME) ?: continue
                if (candidateMime.startsWith("video/")) {
                    trackIndex = i
                    format = candidate
                    mime = candidateMime
                    break
                }
            }
            if (trackIndex < 0 || format == null || mime == null) {
                throw VideoInputException("That file has no video track. Pick a screen recording.")
            }
            extractor.selectTrack(trackIndex)
            return Source(afd, extractor, format, mime)
        } catch (e: VideoInputException) {
            extractor.release()
            afd.close()
            throw e
        } catch (e: IOException) {
            extractor.release()
            afd.close()
            throw VideoInputException("The selected video could not be read.", e)
        } catch (e: RuntimeException) {
            extractor.release()
            afd.close()
            throw VideoInputException("The selected file is not a readable video.", e)
        }
    }

    private fun readRotation(format: MediaFormat): Int {
        return if (format.containsKey(MediaFormat.KEY_ROTATION)) {
            normalizeRotation(format.getInteger(MediaFormat.KEY_ROTATION))
        } else {
            0
        }
    }
}
