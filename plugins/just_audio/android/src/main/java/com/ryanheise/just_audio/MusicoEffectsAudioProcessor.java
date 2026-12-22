package com.ryanheise.just_audio;

import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor.AudioFormat;
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException;
import androidx.media3.common.audio.BaseAudioProcessor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Real-time & offline PCM audio processor providing:
 *   - Smooth exponential Bass Boost (120 Hz low-pass + soft headroom limiter)
 *   - Live Concert 8D Surround tuned to wide-stage binaural acoustics:
 *     88% anchored sub-bass (<140 Hz), wide mid/high stereo field,
 *     gentle +/-36% orbit pan + 0.72 ms ITD + head shadow + early reflections
 *   - Clean 200 Hz high-passed, 3.8 kHz damped Schroeder Concert Hall Reverb
 *     (eliminates sub-bass buildup / speaker tearing at high reverb levels)
 */
final class MusicoEffectsAudioProcessor extends BaseAudioProcessor {
    private static final float TWO_PI = (float) (Math.PI * 2.0);
    private static final double TWO_PI_D = Math.PI * 2.0;
    private static final float SQRT2 = 1.41421356f;
    private static final int ITD_DELAY_LENGTH = 64;
    private static final int EARLY_LENGTH = 4096;
    private static final int AP1_LENGTH = 256;
    private static final int AP2_LENGTH = 128;

    private volatile float bassAmount = 0f;
    private volatile float reverbAmount = 0f;
    private volatile float eightDAmount = 0f;
    private volatile float eightDSpeed = 1.0f;
    private volatile float eightDSpace = 0.75f;

    private int sampleRate;
    private int channelCount;
    private float[] lowState = new float[0];
    private float[] subAnchorState = new float[0];
    private float[] shadowLpState = new float[0];
    private float[] rearLpState = new float[0];
    private float[] reverbHpLpState = new float[0];
    private float[] dampLpState = new float[0];
    private float[][] itdLines = new float[0][];
    private int itdPosition;
    private float[][] earlyLines = new float[0][];
    private int earlyPosition;

    private float[][] ap1Lines = new float[0][];
    private float[][] ap2Lines = new float[0][];
    private int ap1Pos;
    private int ap2Pos;

    private double phaseMain;
    private double phaseSub = 0.4;
    private double phaseElev = 0.9;

    private float[][] delayLines = new float[0][];
    private float[] lastDelayed = new float[0];
    private int delayPosition;

    void setLevels(float bass, float reverb) {
        setLevels(bass, reverb, 0f, 1.0f, 0.75f);
    }

    void setLevels(float bass, float reverb, float eightD, float eightDSpeedMultiplier) {
        setLevels(bass, reverb, eightD, eightDSpeedMultiplier, 0.75f);
    }

    void setLevels(
            float bass,
            float reverb,
            float eightD,
            float eightDSpeedMultiplier,
            float eightDSpaceAmount) {
        bassAmount = clamp01(bass);
        reverbAmount = clamp01(reverb);
        eightDAmount = clamp01(eightD);
        eightDSpeed = clamp(eightDSpeedMultiplier, 0.5f, 2.0f);
        eightDSpace = clamp01(eightDSpaceAmount);
    }

    @Override
    protected AudioFormat onConfigure(AudioFormat inputAudioFormat)
            throws UnhandledAudioFormatException {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            return AudioFormat.NOT_SET;
        }
        sampleRate = inputAudioFormat.sampleRate;
        channelCount = Math.max(1, inputAudioFormat.channelCount);
        ensureState();
        return inputAudioFormat;
    }

    @Override
    public boolean isActive() {
        return inputAudioFormat.encoding == C.ENCODING_PCM_16BIT;
    }

    @Override
    public void queueInput(ByteBuffer inputBuffer) {
        final int remaining = inputBuffer.remaining();
        if (remaining <= 0) return;

        final ByteBuffer outputBuffer = replaceOutputBuffer(remaining);
        outputBuffer.order(ByteOrder.LITTLE_ENDIAN);

        if (sampleRate <= 0 || channelCount <= 0) {
            outputBuffer.put(inputBuffer);
            outputBuffer.flip();
            return;
        }

        final float bass = bassAmount;
        final float reverb = reverbAmount;
        final float eightD = (channelCount == 2) ? eightDAmount : 0f;
        final float space = (eightD > 0.001f) ? eightDSpace : 0f;
        final float effectiveReverb = Math.max(reverb, space * 0.42f);

        if (bass <= 0.001f && effectiveReverb <= 0.001f && eightD <= 0.001f) {
            outputBuffer.put(inputBuffer);
            outputBuffer.flip();
            return;
        }

        final int delayLength = Math.max(1, (int) (sampleRate * 0.30f));

        if (lowState.length < channelCount
                || subAnchorState.length < channelCount
                || shadowLpState.length < channelCount
                || rearLpState.length < channelCount
                || reverbHpLpState.length < channelCount
                || dampLpState.length < channelCount
                || itdLines.length < channelCount
                || itdLines.length == 0
                || itdLines[0] == null
                || itdLines[0].length != ITD_DELAY_LENGTH
                || earlyLines.length < channelCount
                || earlyLines.length == 0
                || earlyLines[0] == null
                || earlyLines[0].length != EARLY_LENGTH
                || ap1Lines.length < channelCount
                || delayLines.length < channelCount
                || delayLines.length == 0
                || delayLines[0] == null
                || delayLines[0].length != delayLength
                || lastDelayed.length < channelCount) {
            ensureState();
        }

        // Bass boost (120 Hz LP) with clean headroom scaling
        final float bassAlpha = 1.0f - (float) Math.exp(-TWO_PI * 120.0f / sampleRate);
        final float effectiveBass = Math.min(1.0f, bass + space * 0.08f);
        final float bassGain = (float) (Math.exp(1.25 * effectiveBass) - 1.0);

        // Live Concert 8D cues (0.12 Hz = ~8.3s orbit, matching R9X3F4Y8rAA)
        final double baseHz = 0.12 * eightDSpeed;
        final double stepMain = TWO_PI_D * baseHz / sampleRate;
        final double stepSub = TWO_PI_D * (baseHz * 0.5) / sampleRate;
        final double stepElev = TWO_PI_D * (baseHz * 0.37) / sampleRate;
        final float anchorAlpha = 1.0f - (float) Math.exp(-TWO_PI * 140.0f / sampleRate);
        final float shadowAlpha = 1.0f - (float) Math.exp(-TWO_PI * 1850.0f / sampleRate);
        final float rearAlpha = 1.0f - (float) Math.exp(-TWO_PI * 2800.0f / sampleRate);
        final float revHpAlpha = 1.0f - (float) Math.exp(-TWO_PI * 200.0f / sampleRate);
        final float dampAlpha = 1.0f - (float) Math.exp(-TWO_PI * 3800.0f / sampleRate);
        final float maxItdSamples = Math.min(36.0f, sampleRate * 0.00072f);

        // 4 stereo early reflections (13/21/34/47 ms)
        final int er1 = Math.max(1, Math.min(EARLY_LENGTH - 2, (int) (sampleRate * 0.013f)));
        final int er2 = Math.max(1, Math.min(EARLY_LENGTH - 2, (int) (sampleRate * 0.021f)));
        final int er3 = Math.max(1, Math.min(EARLY_LENGTH - 2, (int) (sampleRate * 0.034f)));
        final int er4 = Math.max(1, Math.min(EARLY_LENGTH - 2, (int) (sampleRate * 0.047f)));
        final float erGain = (0.08f + 0.20f * space) * eightD;
        // Wide mid/high stereo field (Side/Mid ~0.9x) while keeping sub-bass 88% mono
        final float widthBoost = 1.0f + 0.68f * eightD;
        final float subBlend = 0.88f * eightD;
        final float dryStagePull = 1.0f - 0.14f * space;

        // Clean high-passed Concert Hall Reverb (no sub-bass overload!)
        final float wetGain = effectiveReverb * (eightD > 0.001f ? 0.88f : 0.92f);
        final float dryGain = 1.0f - effectiveReverb * 0.18f;
        final float feedback = 0.34f + effectiveReverb * 0.36f;
        final float selfRatio = eightD > 0.001f ? 0.64f : 0.78f;
        final float crossRatio = 1.0f - selfRatio;

        final int ap1Len = Math.max(16, Math.min(AP1_LENGTH - 1, (int) (sampleRate * 0.0051f)));
        final int ap2Len = Math.max(12, Math.min(AP2_LENGTH - 1, (int) (sampleRate * 0.0019f)));

        final int[] leftTaps = {
            (int) (sampleRate * 0.037f), (int) (sampleRate * 0.073f),
            (int) (sampleRate * 0.127f), (int) (sampleRate * 0.193f),
            (int) (sampleRate * 0.263f)
        };
        final int[] rightTaps = {
            (int) (sampleRate * 0.047f), (int) (sampleRate * 0.089f),
            (int) (sampleRate * 0.143f), (int) (sampleRate * 0.211f),
            (int) (sampleRate * 0.277f)
        };
        final float[] tapGains = { 0.32f, 0.24f, 0.19f, 0.15f, 0.10f };

        inputBuffer.order(ByteOrder.LITTLE_ENDIAN);

        if (channelCount == 2) {
            while (inputBuffer.remaining() >= 4) {
                float dryL = inputBuffer.getShort() / 32768.0f;
                float dryR = inputBuffer.getShort() / 32768.0f;
                float sigL = dryL;
                float sigR = dryR;

                // 1. Bass boost
                if (effectiveBass > 0.001f) {
                    float lowL = lowState[0] + bassAlpha * (dryL - lowState[0]);
                    float lowR = lowState[1] + bassAlpha * (dryR - lowState[1]);
                    lowState[0] = lowL;
                    lowState[1] = lowR;
                    sigL = softClip((dryL + lowL * bassGain) * 0.92f);
                    sigR = softClip((dryR + lowR * bassGain) * 0.92f);
                }

                // 2. Live Concert 8D Binaural Spatializer
                if (eightD > 0.001f) {
                    // Anchor 88% of sub-bass (<140 Hz) in center so low end never tears or drifts.
                    float subL = subAnchorState[0] + anchorAlpha * (sigL - subAnchorState[0]);
                    float subR = subAnchorState[1] + anchorAlpha * (sigR - subAnchorState[1]);
                    subAnchorState[0] = subL;
                    subAnchorState[1] = subR;
                    float subMono = 0.5f * (subL + subR);
                    float hiL = sigL - subL;
                    float hiR = sigR - subR;

                    // Gentle +/-36% orbit pan + wide stereo + 0.72 ms ITD (matches reference 8D profile)
                    float panPos = clamp(
                            (float) (0.84 * Math.sin(phaseMain) + 0.16 * Math.sin(phaseSub)),
                            -1.0f, 1.0f);
                    float frontBack = (float) Math.cos(phaseMain);
                    float elev = (float) Math.sin(phaseElev);

                    float pan = panPos * 0.36f * eightD;
                    float angle = (pan + 1.0f) * 0.25f * (float) Math.PI;
                    float gainL = (float) Math.cos(angle) * SQRT2;
                    float gainR = (float) Math.sin(angle) * SQRT2;

                    float mid = 0.5f * (hiL + hiR);
                    float side = 0.5f * (hiL - hiR);
                    float mixL = (mid * gainL + side * widthBoost * Math.max(0.75f, gainL)) * dryStagePull;
                    float mixR = (mid * gainR - side * widthBoost * Math.max(0.75f, gainR)) * dryStagePull;

                    // Interaural Time Difference (up to 0.72 ms)
                    itdLines[0][itdPosition] = mixL;
                    itdLines[1][itdPosition] = mixR;
                    float delayL = panPos > 0f ? panPos * eightD * maxItdSamples : 0f;
                    float delayR = panPos < 0f ? -panPos * eightD * maxItdSamples : 0f;
                    float itdL = readFractionalDelay(itdLines[0], itdPosition, delayL);
                    float itdR = readFractionalDelay(itdLines[1], itdPosition, delayR);
                    itdPosition = (itdPosition + 1) & (ITD_DELAY_LENGTH - 1);

                    // Opposite-ear head shadow (~1.85 kHz) + natural cross-ear room bleed
                    float shL = shadowLpState[0] + shadowAlpha * (itdL - shadowLpState[0]);
                    float shR = shadowLpState[1] + shadowAlpha * (itdR - shadowLpState[1]);
                    shadowLpState[0] = shL;
                    shadowLpState[1] = shR;
                    float shAmtL = panPos > 0f ? panPos * eightD * 0.34f : 0f;
                    float shAmtR = panPos < 0f ? -panPos * eightD * 0.34f : 0f;
                    float shadL = itdL * (1.0f - shAmtL) + shL * shAmtL + shR * (0.12f * eightD);
                    float shadR = itdR * (1.0f - shAmtR) + shR * shAmtR + shL * (0.12f * eightD);

                    // Rear & elevation pinna darkening (~2.8 kHz)
                    float rearL = rearLpState[0] + rearAlpha * (shadL - rearLpState[0]);
                    float rearR = rearLpState[1] + rearAlpha * (shadR - rearLpState[1]);
                    rearLpState[0] = rearL;
                    rearLpState[1] = rearR;
                    float rearCue = frontBack < 0f ? -frontBack : 0f;
                    float elevCue = elev < 0f ? -elev * 0.30f : 0f;
                    float rearAmt = clamp01((rearCue + elevCue) * eightD * 0.28f);
                    float pinnaL = shadL * (1.0f - rearAmt) + rearL * rearAmt;
                    float pinnaR = shadR * (1.0f - rearAmt) + rearR * rearAmt;

                    // 4-tap cross-panned Concert Hall Early Reflections (13/21/34/47 ms)
                    earlyLines[0][earlyPosition] = pinnaL;
                    earlyLines[1][earlyPosition] = pinnaR;
                    int r1 = (earlyPosition - er1) & (EARLY_LENGTH - 1);
                    int r2 = (earlyPosition - er2) & (EARLY_LENGTH - 1);
                    int r3 = (earlyPosition - er3) & (EARLY_LENGTH - 1);
                    int r4 = (earlyPosition - er4) & (EARLY_LENGTH - 1);
                    float erL = (earlyLines[1][r1] * 0.42f + earlyLines[0][r2] * 0.28f
                            + earlyLines[1][r3] * 0.18f + earlyLines[0][r4] * 0.12f) * erGain;
                    float erR = (earlyLines[0][r1] * 0.42f + earlyLines[1][r2] * 0.28f
                            + earlyLines[0][r3] * 0.18f + earlyLines[1][r4] * 0.12f) * erGain;
                    earlyPosition = (earlyPosition + 1) & (EARLY_LENGTH - 1);

                    sigL = softClip((pinnaL + erL + subMono * subBlend + subL * (1.0f - subBlend)) * 0.90f);
                    sigR = softClip((pinnaR + erR + subMono * subBlend + subR * (1.0f - subBlend)) * 0.90f);

                    phaseMain += stepMain;
                    if (phaseMain >= TWO_PI_D) phaseMain -= TWO_PI_D;
                    phaseSub += stepSub;
                    if (phaseSub >= TWO_PI_D) phaseSub -= TWO_PI_D;
                    phaseElev += stepElev;
                    if (phaseElev >= TWO_PI_D) phaseElev -= TWO_PI_D;
                }

                // 3. High-Passed & Damped All-Pass Concert Hall Reverb (zero sub-bass tearing!)
                if (effectiveReverb > 0.001f) {
                    float revLpL = reverbHpLpState[0] + revHpAlpha * (sigL - reverbHpLpState[0]);
                    float revLpR = reverbHpLpState[1] + revHpAlpha * (sigR - reverbHpLpState[1]);
                    reverbHpLpState[0] = revLpL;
                    reverbHpLpState[1] = revLpR;
                    // Strip <200 Hz out of reverb send so sub-bass never builds up and tears speakers
                    float revSendL = sigL - revLpL;
                    float revSendR = sigR - revLpR;

                    float[] lineL = delayLines[0];
                    float[] lineR = delayLines[1];
                    float delayedL = readReverbTaps(lineL, leftTaps, tapGains, delayPosition, delayLength);
                    float delayedR = readReverbTaps(lineR, rightTaps, tapGains, delayPosition, delayLength);

                    float dampedL = dampLpState[0] + dampAlpha * (delayedL - dampLpState[0]);
                    float dampedR = dampLpState[1] + dampAlpha * (delayedR - dampLpState[1]);
                    dampLpState[0] = dampedL;
                    dampLpState[1] = dampedR;

                    float crossL = dampedL * selfRatio + lastDelayed[1] * crossRatio;
                    float crossR = dampedR * selfRatio + lastDelayed[0] * crossRatio;
                    lastDelayed[0] = dampedL;
                    lastDelayed[1] = dampedR;

                    lineL[delayPosition] = softClip(revSendL + crossL * feedback);
                    lineR[delayPosition] = softClip(revSendR + crossR * feedback);

                    float diffL = processAllPass(ap1Lines[0], ap1Pos, ap1Len, crossL, 0.48f);
                    diffL = processAllPass(ap2Lines[0], ap2Pos, ap2Len, diffL, 0.42f);
                    float diffR = processAllPass(ap1Lines[1], ap1Pos, ap1Len, crossR, 0.48f);
                    diffR = processAllPass(ap2Lines[1], ap2Pos, ap2Len, diffR, 0.42f);
                    ap1Pos = (ap1Pos + 1) % ap1Len;
                    ap2Pos = (ap2Pos + 1) % ap2Len;

                    sigL = softClip(sigL * dryGain + diffL * wetGain);
                    sigR = softClip(sigR * dryGain + diffR * wetGain);
                    delayPosition = (delayPosition + 1) % delayLength;
                }

                outputBuffer.putShort(floatToPcm16(sigL));
                outputBuffer.putShort(floatToPcm16(sigR));
            }
        } else {
            int sampleIndex = 0;
            while (inputBuffer.remaining() >= 2) {
                int ch = sampleIndex % channelCount;
                float dry = inputBuffer.getShort() / 32768.0f;
                float out = dry;

                if (effectiveBass > 0.001f) {
                    float low = lowState[ch] + bassAlpha * (dry - lowState[ch]);
                    lowState[ch] = low;
                    out = softClip((dry + low * bassGain) * 0.92f);
                }

                if (reverb > 0.001f && delayLines[ch] != null && delayLines[ch].length == delayLength) {
                    float revLp = reverbHpLpState[ch] + revHpAlpha * (out - reverbHpLpState[ch]);
                    reverbHpLpState[ch] = revLp;
                    float revSend = out - revLp;
                    int[] taps = (ch == 0) ? leftTaps : rightTaps;
                    float delayed = readReverbTaps(delayLines[ch], taps, tapGains, delayPosition, delayLength);
                    lastDelayed[ch] = delayed;
                    delayLines[ch][delayPosition] = softClip(revSend + delayed * feedback);
                    out = softClip(out * dryGain + delayed * wetGain);
                }

                outputBuffer.putShort(floatToPcm16(out));
                sampleIndex++;
                if (sampleIndex % channelCount == 0) {
                    delayPosition = (delayPosition + 1) % delayLength;
                }
            }
        }

        while (inputBuffer.hasRemaining()) {
            outputBuffer.put(inputBuffer.get());
        }
        outputBuffer.flip();
    }

    private static float processAllPass(float[] buf, int pos, int len, float input, float g) {
        float delayed = buf[pos];
        float v = input - g * delayed;
        buf[pos] = v;
        return delayed + g * v;
    }

    private static float readReverbTaps(
            float[] line,
            int[] taps,
            float[] tapGains,
            int delayPosition,
            int delayLength) {
        float delayed = 0.0f;
        for (int i = 0; i < taps.length; i++) {
            int tap = taps[i];
            if (tap <= 0 || tap >= delayLength) continue;
            int readIdx = delayPosition - tap;
            if (readIdx < 0) readIdx += delayLength;
            delayed += line[readIdx] * tapGains[i];
        }
        return delayed;
    }

    private static float readFractionalDelay(float[] buffer, int writeIdx, float delaySamples) {
        int mask = ITD_DELAY_LENGTH - 1;
        int dInt = (int) delaySamples;
        float frac = delaySamples - dInt;
        int idx0 = (writeIdx - dInt) & mask;
        int idx1 = (idx0 - 1) & mask;
        return buffer[idx0] * (1.0f - frac) + buffer[idx1] * frac;
    }

    @Override
    protected void onFlush() {
        if (lowState.length == channelCount) Arrays.fill(lowState, 0.0f);
        if (subAnchorState.length == channelCount) Arrays.fill(subAnchorState, 0.0f);
        if (shadowLpState.length == channelCount) Arrays.fill(shadowLpState, 0.0f);
        if (rearLpState.length == channelCount) Arrays.fill(rearLpState, 0.0f);
        if (reverbHpLpState.length == channelCount) Arrays.fill(reverbHpLpState, 0.0f);
        if (dampLpState.length == channelCount) Arrays.fill(dampLpState, 0.0f);
    }

    @Override
    protected void onReset() {
        sampleRate = 0;
        channelCount = 0;
        lowState = new float[0];
        subAnchorState = new float[0];
        shadowLpState = new float[0];
        rearLpState = new float[0];
        reverbHpLpState = new float[0];
        dampLpState = new float[0];
        itdLines = new float[0][];
        itdPosition = 0;
        earlyLines = new float[0][];
        earlyPosition = 0;
        ap1Lines = new float[0][];
        ap2Lines = new float[0][];
        ap1Pos = 0;
        ap2Pos = 0;
        phaseMain = 0.0;
        phaseSub = 0.4;
        phaseElev = 0.9;
        delayLines = new float[0][];
        lastDelayed = new float[0];
        delayPosition = 0;
    }

    private void ensureState() {
        lowState = new float[channelCount];
        subAnchorState = new float[channelCount];
        shadowLpState = new float[channelCount];
        rearLpState = new float[channelCount];
        reverbHpLpState = new float[channelCount];
        dampLpState = new float[channelCount];
        itdLines = new float[channelCount][ITD_DELAY_LENGTH];
        itdPosition = 0;
        earlyLines = new float[channelCount][EARLY_LENGTH];
        earlyPosition = 0;
        ap1Lines = new float[channelCount][AP1_LENGTH];
        ap2Lines = new float[channelCount][AP2_LENGTH];
        ap1Pos = 0;
        ap2Pos = 0;
        int delayLength = Math.max(1, (int) (sampleRate * 0.30f));
        delayLines = new float[channelCount][delayLength];
        lastDelayed = new float[channelCount];
        delayPosition = 0;
    }

    private static float clamp01(float v) {
        return clamp(v, 0f, 1f);
    }

    private static float clamp(float v, float min, float max) {
        return v < min ? min : (v > max ? max : v);
    }

    private static float softClip(float s) {
        return (float) Math.tanh(s);
    }

    private static short floatToPcm16(float s) {
        if (s > 1f) s = 1f;
        if (s < -1f) s = -1f;
        return (short) Math.round(s * 32767.0f);
    }
}
