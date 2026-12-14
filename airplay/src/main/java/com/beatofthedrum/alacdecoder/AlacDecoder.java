package com.beatofthedrum.alacdecoder;

/**
 * RavCast: ALAC frame decoder for AirPlay audio, configured straight from the stream parameters
 * (AirPlay sends no ALAC magic cookie). Defaults are those of every AirPlay sender:
 * 352 frames per packet, 16 bit, 2 channels, rice 40/10/14, 44100 Hz.
 */
public final class AlacDecoder {

    private final AlacFile alac;
    private final int[] out;
    private byte[] in = new byte[4096];

    public AlacDecoder(int framesPerPacket) {
        alac = AlacDecodeUtils.create_alac(16, 2);
        alac.setinfo_max_samples_per_frame = framesPerPacket;
        alac.setinfo_7a = 0;
        alac.setinfo_sample_size = 16;
        alac.setinfo_rice_historymult = 40;
        alac.setinfo_rice_initialhistory = 10;
        alac.setinfo_rice_kmodifier = 14;
        alac.setinfo_7f = 2;
        alac.setinfo_80 = 255;
        alac.setinfo_82 = 0;
        alac.setinfo_86 = 0;
        alac.setinfo_8a_rate = 44100;
        out = new int[Math.max(framesPerPacket, 4096) * 2];
    }

    /** Decodes one packet into interleaved 16-bit stereo PCM. @return number of shorts written */
    public int decode(byte[] data, int offset, int length, short[] pcm) {
        // the bit reader peeks up to 4 bytes past the current position: pad with zeros
        if (in.length < length + 8) {
            in = new byte[length + 8];
        }
        System.arraycopy(data, offset, in, 0, length);
        java.util.Arrays.fill(in, length, length + 8, (byte) 0);
        int bytes = AlacDecodeUtils.decode_frame(alac, in, out, 0);
        int samples = Math.min(bytes / 2, pcm.length);
        for (int i = 0; i < samples; i++) {
            pcm[i] = (short) out[i];
        }
        return samples;
    }
}
