package com.google.wear.watchface.dfx.memory

import com.google.wear.watchface.dfx.memory.ImageProcessor.ImageData
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.SequenceInputStream
import javax.imageio.ImageIO

/** JVM-specific implementation of ImageProcessor using AWT and ImageIO. */
class JvmImageProcessor(private val evaluationSettings: EvaluationSettings) : ImageProcessor {
    override fun createImageReader(
        stream: InputStream,
        imageName: String,
    ): ImageProcessor.ImageReader? {
        val imageInputStream = ImageIO.createImageInputStream(stream)
        val imageReaders = ImageIO.getImageReaders(imageInputStream)

        if (!imageReaders.hasNext()) {
            return null
        }

        val reader = imageReaders.next()
        if (reader.formatName.equals("webp", ignoreCase = true)) {
            // TwelveMonkeys' WebPImageReader (LSBBitReader.resetBuffer / refillBuffer) calls
            // imageInput.readLong() (8 bytes) when initializing or refilling its bit buffer, and
            // its EOFException fallback in resetBuffer() calls refillBuffer() which immediately
            // calls readLong() again without guarding EOF. Valid lossless (VP8L) WebP files with
            // fewer than 8 bytes remaining in the bitstream (e.g., tiny 28-32 byte images)
            // therefore throw EOFException. Appending 8 trailing zero bytes satisfies the 8-byte
            // lookahead without altering WebP's length-delimited RIFF/VP8L chunks or pixels.
            imageInputStream.seek(0)
            val rewoundStream =
                object : InputStream() {
                    override fun read(): Int = imageInputStream.read()

                    override fun read(b: ByteArray, off: Int, len: Int): Int =
                        imageInputStream.read(b, off, len)

                    override fun close() = imageInputStream.close()
                }
            val paddedWebpStream =
                SequenceInputStream(
                    rewoundStream,
                    ByteArrayInputStream(ByteArray(WEBP_EOF_PADDING_BYTES)),
                )
            reader.input = ImageIO.createImageInputStream(paddedWebpStream)
        } else {
            reader.input = imageInputStream
        }

        return object : ImageProcessor.ImageReader {
            override fun getWidth(imageIndex: Int) = reader.getWidth(imageIndex)

            override fun getHeight(imageIndex: Int) = reader.getHeight(imageIndex)

            override val numImages: Int = reader.getNumImages(true)

            override fun read(imageIndex: Int): ImageData {
                val bufferedImage = try {
                    reader.read(imageIndex)
                } catch (e: Exception) {
                    when (e) {
                        is NullPointerException, is ArrayIndexOutOfBoundsException -> {
                            // The ImageIO WebP plug in throws a NPE when parsing a webp that is malformed,
                            // but android can recover and render the image. In that case, we switch to an
                            // overestimated ImageData object, representing a full white image
                            if (evaluationSettings.verbose) {
                                println("Failed parsing image resource $imageName. This may lead to an overestimated memory footprint.")
                            }
                            null
                        }
                        else -> throw e
                    }
                }

                return object : ImageData {
                    override val width: Int = bufferedImage?.width ?: reader.getWidth(imageIndex)

                    override val height: Int = bufferedImage?.height ?: reader.getHeight(imageIndex)

                    override fun getRgb(x: Int, y: Int): Int {
                        // -1 corresponds to a full white pixel
                        return bufferedImage?.getRGB(x, y) ?: -1
                    }
                }
            }
        }
    }

    companion object {
        private const val WEBP_EOF_PADDING_BYTES = 8
    }
}
