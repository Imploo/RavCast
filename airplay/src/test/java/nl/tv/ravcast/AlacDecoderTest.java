package nl.tv.ravcast;

import com.beatofthedrum.alacdecoder.AlacDecoder;
import org.junit.Test;

import java.io.DataInputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.Assert.assertEquals;

/**
 * ALAC packets made by macOS afconvert (2 s, stereo noise + tones, 4096 frames per packet), decoded here and
 * compared sample by sample with the original PCM (ALAC is lossless).
 */
public class AlacDecoderTest {

    @Test
    public void matchesOriginal() throws Exception {
        ByteBuffer expected;
        try (InputStream in = getClass().getResourceAsStream("/alac-expected.pcm")) {
            expected = ByteBuffer.wrap(in.readAllBytes()).order(ByteOrder.LITTLE_ENDIAN);
        }
        AlacDecoder decoder = new AlacDecoder(4096);
        short[] pcm = new short[8192];
        int samples = 0;
        try (DataInputStream in = new DataInputStream(getClass().getResourceAsStream("/alac-packets.bin"))) {
            while (in.available() > 0) {
                byte[] packet = new byte[in.readInt()];
                in.readFully(packet);
                int n = decoder.decode(packet, 0, packet.length, pcm);
                for (int i = 0; i < n && expected.hasRemaining(); i++, samples++) {
                    assertEquals("sample " + samples, expected.getShort(), pcm[i]);
                }
            }
        }
        assertEquals(44100 * 2 * 2, samples);
    }
}
