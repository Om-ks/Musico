package com.ryanheise.just_audio;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Build;
import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.SonicAudioProcessor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Exports an audio file with the exact same DSP chain used during live ExoPlayer playback:
 *   MediaExtractor -> MediaCodec decoder -> MusicoEffectsAudioProcessor (bass + reverb)
 *   -> SonicAudioProcessor (speed + pitch) -> MediaCodec AAC encoder -> MediaMuxer (.m4a).
 */
public final class MusicoOfflineAudioExporter {
    private static final long TIMEOUT_US = 10_000L;
    private static final int AAC_BITRATE = 256_000;
    private static final int MAX_ENCODER_INPUT_BYTES = 65_536;

    private MusicoOfflineAudioExporter() {}

    public static void exportWithEffects(
            String sourcePath,
            String outputPath,
            float bass,
            float reverb,
            float speed,
            float pitch) throws Exception {
        exportWithEffects(sourcePath, outputPath, bass, reverb, speed, pitch, 0f, 1.0f, 0.75f);
    }

    public static void exportWithEffects(
            String sourcePath,
            String outputPath,
            float bass,
            float reverb,
            float speed,
            float pitch,
            float eightD,
            float eightDSpeed) throws Exception {
        exportWithEffects(sourcePath, outputPath, bass, reverb, speed, pitch, eightD, eightDSpeed, 0.75f);
    }

    public static void exportWithEffects(
            String sourcePath,
            String outputPath,
            float bass,
            float reverb,
            float speed,
            float pitch,
            float eightD,
            float eightDSpeed,
            float eightDSpace) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec decoder = null;
        MediaCodec encoder = null;
        MediaMuxer muxer = null;
        boolean muxerStarted = false;

        try {
            extractor.setDataSource(sourcePath);
            int audioTrackIndex = findAudioTrack(extractor);
            if (audioTrackIndex < 0) {
                throw new IllegalArgumentException("No audio track found in source file");
            }
            extractor.selectTrack(audioTrackIndex);

            MediaFormat trackFormat = extractor.getTrackFormat(audioTrackIndex);
            String mime = trackFormat.getString(MediaFormat.KEY_MIME);
            if (mime == null) {
                throw new IllegalArgumentException("Missing audio MIME type");
            }

            decoder = MediaCodec.createDecoderByType(mime);
            decoder.configure(trackFormat, null, null, 0);
            decoder.start();

            int sampleRate = trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    : 44100;
            int channelCount = trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    : 2;
            int pcmEncoding = android.media.AudioFormat.ENCODING_PCM_16BIT;

            PipelineState pipeline = null;

            MediaCodec.BufferInfo decInfo = new MediaCodec.BufferInfo();
            boolean extractorDone = false;
            boolean decoderDone = false;

            while (!decoderDone) {
                // Feed compressed input packets into decoder.
                if (!extractorDone) {
                    int inIdx = decoder.dequeueInputBuffer(TIMEOUT_US);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = decoder.getInputBuffer(inIdx);
                        if (inBuf != null) {
                            inBuf.clear();
                            int sampleSize = extractor.readSampleData(inBuf, 0);
                            if (sampleSize < 0) {
                                decoder.queueInputBuffer(
                                        inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                extractorDone = true;
                            } else {
                                long ptsUs = extractor.getSampleTime();
                                if (ptsUs < 0) ptsUs = 0;
                                decoder.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, 0);
                                extractor.advance();
                            }
                        }
                    }
                }

                // Drain decoded PCM frames from decoder.
                int outIdx = decoder.dequeueOutputBuffer(decInfo, TIMEOUT_US);
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFmt = decoder.getOutputFormat();
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channelCount = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        pcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING);
                    }
                    if (channelCount < 1 || channelCount > 2) {
                        throw new UnsupportedOperationException(
                                "Unsupported channel count for fast export: " + channelCount);
                    }
                    if (pipeline == null) {
                        pipeline = createPipeline(
                                outputPath, sampleRate, channelCount, bass, reverb, speed, pitch, eightD, eightDSpeed, eightDSpace);
                        encoder = pipeline.encoder;
                        muxer = pipeline.muxer;
                    }
                } else if (outIdx >= 0) {
                    ByteBuffer decBuf = decoder.getOutputBuffer(outIdx);
                    if (decBuf != null && decInfo.size > 0
                            && (decInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        if (pipeline == null) {
                            if (channelCount < 1 || channelCount > 2) {
                                throw new UnsupportedOperationException(
                                        "Unsupported channel count for fast export: " + channelCount);
                            }
                            pipeline = createPipeline(
                                    outputPath, sampleRate, channelCount, bass, reverb, speed, pitch, eightD, eightDSpeed, eightDSpace);
                            encoder = pipeline.encoder;
                            muxer = pipeline.muxer;
                        }
                        decBuf.position(decInfo.offset);
                        decBuf.limit(decInfo.offset + decInfo.size);
                        decBuf.order(ByteOrder.LITTLE_ENDIAN);

                        ByteBuffer pcm16 = ensurePcm16(decBuf, pcmEncoding, pipeline);
                        processChunk(pcm16, pipeline);
                    }
                    decoder.releaseOutputBuffer(outIdx, false);
                    if ((decInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        decoderDone = true;
                    }
                }
            }

            if (pipeline == null) {
                throw new IllegalStateException("Decoder produced no PCM frames");
            }

            // Allow reverb delay lines (including 8D ambient shimmer) to ring out cleanly at track end.
            if (reverb > 0.001f || eightD > 0.001f) {
                int tailFrames = Math.max(1, (int) (sampleRate * 0.45f));
                int tailBytes = tailFrames * channelCount * 2;
                ByteBuffer silence = ByteBuffer.allocateDirect(tailBytes).order(ByteOrder.LITTLE_ENDIAN);
                silence.limit(tailBytes);
                processChunk(silence, pipeline);
            }

            // Flush end of stream through MusicoEffectsAudioProcessor -> SonicAudioProcessor -> Encoder.
            pipeline.effects.queueEndOfStream();
            drainEffectsAndFeedSonic(pipeline);

            if (pipeline.sonic.isActive()) {
                pipeline.sonic.queueEndOfStream();
                while (!pipeline.sonic.isEnded()) {
                    ByteBuffer sonicOut = pipeline.sonic.getOutput();
                    if (sonicOut.hasRemaining()) {
                        feedEncoder(sonicOut, pipeline);
                    } else {
                        break;
                    }
                }
            }

            signalEncoderEndOfStream(pipeline);
            drainEncoder(pipeline, true);
            muxerStarted = pipeline.muxerStarted;
        } finally {
            runQuietly(() -> extractor.release());
            if (decoder != null) {
                MediaCodec d = decoder;
                runQuietly(() -> {
                    d.stop();
                    d.release();
                });
            }
            if (encoder != null) {
                MediaCodec e = encoder;
                runQuietly(() -> {
                    e.stop();
                    e.release();
                });
            }
            if (muxer != null) {
                MediaMuxer m = muxer;
                boolean started = muxerStarted;
                runQuietly(() -> {
                    if (started) m.stop();
                    m.release();
                });
            }
        }
    }

    private static int findAudioTrack(MediaExtractor extractor) {
        int count = extractor.getTrackCount();
        for (int i = 0; i < count; i++) {
            MediaFormat format = extractor.getTrackFormat(i);
            String mime = format.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) {
                return i;
            }
        }
        return -1;
    }

    private static PipelineState createPipeline(
            String outputPath,
            int sampleRate,
            int channelCount,
            float bass,
            float reverb,
            float speed,
            float pitch,
            float eightD,
            float eightDSpeed,
            float eightDSpace) throws Exception {
        MusicoEffectsAudioProcessor effects = new MusicoEffectsAudioProcessor();
        effects.setLevels(bass, reverb, eightD, eightDSpeed, eightDSpace);

        AudioProcessor.AudioFormat baseFormat = new AudioProcessor.AudioFormat(
                sampleRate, channelCount, C.ENCODING_PCM_16BIT);
        AudioProcessor.AudioFormat effectsOutFormat = effects.configure(baseFormat);
        if (effectsOutFormat.encoding != C.ENCODING_PCM_16BIT) {
            effectsOutFormat = baseFormat;
        }
        effects.flush();

        SonicAudioProcessor sonic = new SonicAudioProcessor();
        sonic.setSpeed(clamp(speed, 0.5f, 2.0f));
        sonic.setPitch(clamp(pitch, 0.5f, 2.0f));
        AudioProcessor.AudioFormat sonicOutFormat = sonic.configure(effectsOutFormat);
        sonic.flush();

        int outSampleRate = sonicOutFormat.sampleRate > 0 ? sonicOutFormat.sampleRate : sampleRate;
        int outChannels = sonicOutFormat.channelCount > 0 ? sonicOutFormat.channelCount : channelCount;

        MediaFormat encFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, outSampleRate, outChannels);
        encFormat.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        encFormat.setInteger(MediaFormat.KEY_BIT_RATE, AAC_BITRATE);
        encFormat.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_ENCODER_INPUT_BYTES);

        MediaCodec encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        encoder.start();

        MediaMuxer muxer = new MediaMuxer(outputPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        return new PipelineState(effects, sonic, encoder, muxer, outSampleRate, outChannels);
    }

    private static ByteBuffer ensurePcm16(
            ByteBuffer input,
            int pcmEncoding,
            PipelineState pipeline) {
        if (pcmEncoding == android.media.AudioFormat.ENCODING_PCM_16BIT) {
            return input;
        }
        if (pcmEncoding == android.media.AudioFormat.ENCODING_PCM_FLOAT) {
            int floatSamples = input.remaining() / 4;
            int neededBytes = floatSamples * 2;
            if (pipeline.pcmScratch == null || pipeline.pcmScratch.capacity() < neededBytes) {
                pipeline.pcmScratch = ByteBuffer.allocateDirect(neededBytes).order(ByteOrder.LITTLE_ENDIAN);
            } else {
                pipeline.pcmScratch.clear();
            }
            for (int i = 0; i < floatSamples; i++) {
                float v = input.getFloat();
                if (v > 1f) v = 1f;
                if (v < -1f) v = -1f;
                pipeline.pcmScratch.putShort((short) Math.round(v * 32767.0f));
            }
            pipeline.pcmScratch.flip();
            return pipeline.pcmScratch;
        }
        throw new UnsupportedOperationException("Unsupported PCM encoding: " + pcmEncoding);
    }

    private static void processChunk(ByteBuffer pcm16, PipelineState pipeline) throws IOException {
        if (!pcm16.hasRemaining()) return;
        pipeline.effects.queueInput(pcm16);
        drainEffectsAndFeedSonic(pipeline);
    }

    private static void drainEffectsAndFeedSonic(PipelineState pipeline) throws IOException {
        ByteBuffer processed = pipeline.effects.getOutput();
        if (!processed.hasRemaining()) return;
        if (pipeline.sonic.isActive()) {
            pipeline.sonic.queueInput(processed);
            while (true) {
                ByteBuffer sonicOut = pipeline.sonic.getOutput();
                if (!sonicOut.hasRemaining()) break;
                feedEncoder(sonicOut, pipeline);
            }
        } else {
            feedEncoder(processed, pipeline);
        }
    }

    private static void feedEncoder(ByteBuffer pcm, PipelineState pipeline) throws IOException {
        int bytesPerFrame = Math.max(2, pipeline.outChannels * 2);
        while (pcm.hasRemaining()) {
            drainEncoder(pipeline, false);
            int inIdx = pipeline.encoder.dequeueInputBuffer(TIMEOUT_US);
            if (inIdx < 0) continue;

            ByteBuffer dst = pipeline.encoder.getInputBuffer(inIdx);
            if (dst == null) continue;
            dst.clear();

            int toCopy = Math.min(dst.remaining(), pcm.remaining());
            int origLimit = pcm.limit();
            pcm.limit(pcm.position() + toCopy);
            dst.put(pcm);
            pcm.limit(origLimit);

            long ptsUs = (pipeline.totalEncodedInputBytes / bytesPerFrame) * 1_000_000L / pipeline.outSampleRate;
            pipeline.totalEncodedInputBytes += toCopy;
            pipeline.encoder.queueInputBuffer(inIdx, 0, toCopy, ptsUs, 0);
            drainEncoder(pipeline, false);
        }
    }

    private static void signalEncoderEndOfStream(PipelineState pipeline) throws IOException {
        int bytesPerFrame = Math.max(2, pipeline.outChannels * 2);
        long ptsUs = (pipeline.totalEncodedInputBytes / bytesPerFrame) * 1_000_000L / pipeline.outSampleRate;
        while (true) {
            drainEncoder(pipeline, false);
            int inIdx = pipeline.encoder.dequeueInputBuffer(TIMEOUT_US);
            if (inIdx >= 0) {
                pipeline.encoder.queueInputBuffer(
                        inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                return;
            }
        }
    }

    private static void drainEncoder(PipelineState pipeline, boolean drainUntilEos) throws IOException {
        MediaCodec.BufferInfo info = pipeline.encInfo;
        int emptyTries = 0;
        while (true) {
            int outIdx = pipeline.encoder.dequeueOutputBuffer(
                    info, drainUntilEos ? TIMEOUT_US : 0L);
            if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!drainUntilEos) break;
                emptyTries++;
                if (emptyTries > 250) break;
            } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                emptyTries = 0;
                if (!pipeline.muxerStarted) {
                    pipeline.muxerTrackIndex = pipeline.muxer.addTrack(pipeline.encoder.getOutputFormat());
                    pipeline.muxer.start();
                    pipeline.muxerStarted = true;
                }
            } else if (outIdx >= 0) {
                emptyTries = 0;
                ByteBuffer encoded = pipeline.encoder.getOutputBuffer(outIdx);
                if (encoded != null
                        && info.size > 0
                        && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        && pipeline.muxerStarted) {
                    encoded.position(info.offset);
                    encoded.limit(info.offset + info.size);
                    pipeline.muxer.writeSampleData(pipeline.muxerTrackIndex, encoded, info);
                }
                pipeline.encoder.releaseOutputBuffer(outIdx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break;
                }
            }
        }
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    private static void runQuietly(ThrowingRunnable action) {
        try {
            action.run();
        } catch (Throwable ignored) {}
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static final class PipelineState {
        final MusicoEffectsAudioProcessor effects;
        final SonicAudioProcessor sonic;
        final MediaCodec encoder;
        final MediaMuxer muxer;
        final int outSampleRate;
        final int outChannels;
        final MediaCodec.BufferInfo encInfo = new MediaCodec.BufferInfo();
        ByteBuffer pcmScratch;
        long totalEncodedInputBytes = 0L;
        int muxerTrackIndex = -1;
        boolean muxerStarted = false;

        PipelineState(
                MusicoEffectsAudioProcessor effects,
                SonicAudioProcessor sonic,
                MediaCodec encoder,
                MediaMuxer muxer,
                int outSampleRate,
                int outChannels) {
            this.effects = effects;
            this.sonic = sonic;
            this.encoder = encoder;
            this.muxer = muxer;
            this.outSampleRate = outSampleRate;
            this.outChannels = outChannels;
        }
    }
}
