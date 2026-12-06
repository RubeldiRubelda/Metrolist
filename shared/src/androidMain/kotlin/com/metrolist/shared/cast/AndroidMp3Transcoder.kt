package com.metrolist.shared.cast

import com.metrolist.shared.network.PublicArtworkDns
import com.metrolist.shared.network.sharedOkHttpClient
import com.metrolist.shared.playback.ffmpeg.DirectMediaRedirectInterceptor
import com.metrolist.shared.utils.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_MP3
import org.bytedeco.ffmpeg.global.avcodec.avcodec_find_encoder_by_name
import org.bytedeco.javacv.FFmpegFrameGrabber
import org.bytedeco.javacv.FFmpegFrameRecorder
import java.io.File
import java.util.concurrent.TimeUnit

/** Experimental ARM64 Android DLNA compatibility path. */
object AndroidMp3Transcoder {
    suspend fun convert(cacheDir: File, media: CastMedia): File = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        val resource = media.resource
        val length = requireNotNull(resource.contentLengthBytes)
        require(length in 1L..32_000_000L)
        require(media.durationMs in 1L..600_000L)
        val source = File.createTempFile("cast-source-", ".audio", cacheDir)
        val target = File.createTempFile("cast-mp3-", ".mp3", cacheDir)
        var success = false
        var stage = "download"
        try {
            Logger.d("CastProxy", "Preparing experimental MP3")
            val client = sharedOkHttpClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor(DirectMediaRedirectInterceptor)
                .dns(PublicArtworkDns)
                .readTimeout(30, TimeUnit.SECONDS)
                .build()
            source.outputStream().buffered().use { output ->
                var offset = 0L
                while (offset < length) {
                    context.ensureActive()
                    val end = minOf(offset + 262_143L, length - 1)
                    val request = Request.Builder().url(validatedGoogleVideoUrl(resource.url))
                    resource.headers.forEach { (key, value) ->
                        if (!key.equals("Range", ignoreCase = true)) request.header(key, value)
                    }
                    request.header("Range", "bytes=$offset-$end")
                    client.newCall(request.build()).execute().use { response ->
                        val body = response.body
                        val expected = end - offset + 1
                        val receivedRange = response.header("Content-Range")?.takeIf {
                            it.matches(Regex("""bytes (\d+-\d+|\*)/(\d+|\*)""", RegexOption.IGNORE_CASE))
                        }
                        Logger.d(
                            "CastProxy",
                            "MP3 source HTTP ${response.code}, requested=$offset-$end/$length, received=${receivedRange ?: "missing or invalid"}, length=${body.contentLength()}, expected=$expected",
                        )
                        check(response.code == 206 &&
                            response.header("Content-Range") == "bytes $offset-$end/$length" &&
                            body.contentLength() == expected) {
                            "MP3 source range rejected: HTTP ${response.code}, offset=$offset"
                        }
                        val bytes = body.bytes()
                        check(bytes.size.toLong() == expected)
                        output.write(bytes)
                    }
                    offset = end + 1
                }
            }
            context.ensureActive()
            Logger.d("CastProxy", "MP3 source downloaded, bytes=${source.length()}")
            stage = "encoder_lookup"
            val encoderAvailable = avcodec_find_encoder_by_name("libmp3lame")?.isNull == false
            Logger.d("CastProxy", "libmp3lame available=$encoderAvailable")
            check(encoderAvailable) { "MP3 encoder unavailable" }
            stage = "decoder_start"
            FFmpegFrameGrabber(source).use { grabber ->
                grabber.start()
                Logger.d("CastProxy", "MP3 decoder ready, rate=${grabber.sampleRate}, channels=${grabber.audioChannels}")
                stage = "encoder_start"
                FFmpegFrameRecorder(target, 2).use { recorder ->
                    recorder.format = "mp3"
                    recorder.audioCodec = AV_CODEC_ID_MP3
                    recorder.audioCodecName = "libmp3lame"
                    recorder.audioBitrate = 128_000
                    recorder.sampleRate = 44_100
                    recorder.setMetadata("title", media.title)
                    media.artist?.takeIf(String::isNotBlank)?.let { recorder.setMetadata("artist", it) }
                    media.album?.takeIf(String::isNotBlank)?.let { recorder.setMetadata("album", it) }
                    recorder.start()
                    Logger.d("CastProxy", "MP3 encoder started")
                    stage = "encode"
                    while (true) {
                        context.ensureActive()
                        val frame = grabber.grabSamples() ?: break
                        recorder.record(frame)
                    }
                    stage = "encoder_finish"
                    recorder.stop()
                }
                grabber.stop()
            }
            context.ensureActive()
            stage = "validate_output"
            check(target.length() > 1024)
            Logger.d("CastProxy", "MP3 ready, length=${target.length()}")
            success = true
            target
        } catch (error: Exception) {
            Logger.w("CastProxy", "MP3 conversion failed at $stage (${error.javaClass.simpleName})")
            throw error
        } catch (error: LinkageError) {
            Logger.w("CastProxy", "MP3 native library unavailable (${error.javaClass.simpleName})")
            throw IllegalStateException("MP3 native library unavailable")
        } finally {
            source.delete()
            if (!success) target.delete()
        }
    }
}
