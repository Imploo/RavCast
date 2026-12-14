package com.github.serezhka.airplay.server.internal.handler.audio;

import com.github.serezhka.airplay.protocol.FairPlaySession;
import com.github.serezhka.airplay.server.Playback;
import com.github.serezhka.airplay.server.internal.packet.AudioPacket;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Small reorder buffer for RTP audio. Sequence numbers are 16 bit and wrap (after ~9 minutes of ALAC),
 * so ordering uses modular distance. A packet that stays missing while {@link #MAX_WAIT} later packets
 * have arrived is treated as lost, so one dropped datagram never stalls the stream.
 */
@Slf4j
@RequiredArgsConstructor
public class AudioHandler extends ChannelInboundHandlerAdapter {

    private static final int SLOTS = 512;
    private static final int MAX_WAIT = 16;

    private final FairPlaySession airPlay;
    private final Playback dataConsumer;

    private final AudioPacket[] buffer = new AudioPacket[SLOTS];

    /** Next sequence number to hand out, or -1 before the first packet. */
    private int expected = -1;
    /** Highest sequence number seen, as distance from {@link #expected}. */
    private int ahead;

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        AudioPacket packet = (AudioPacket) msg;
        int seq = packet.getSequenceNumber() & 0xFFFF;
        if (expected < 0) {
            expected = seq;
        }
        int distance = (short) (seq - expected); // signed 16-bit distance
        if (distance < 0) {
            if (distance > -SLOTS) {
                return; // late or duplicate
            }
            distance = SLOTS; // far behind: the sender restarted its sequence
        }
        if (distance >= SLOTS) {
            log.debug("Audio sequence jump {} -> {}, resetting", expected, seq);
            java.util.Arrays.fill(buffer, null);
            expected = seq;
            distance = 0;
            ahead = 0;
        }
        buffer[seq % SLOTS] = packet;
        ahead = Math.max(ahead, distance);
        drain();
    }

    private void drain() throws Exception {
        while (true) {
            AudioPacket packet = buffer[expected % SLOTS];
            if (packet != null && (packet.getSequenceNumber() & 0xFFFF) == expected) {
                buffer[expected % SLOTS] = null;
                int size = packet.getEncodedAudioSize();
                airPlay.decryptAudio(packet.getEncodedAudio(), size);
                dataConsumer.onAudio(packet.getEncodedAudio(), 0, size);
            } else if (ahead > MAX_WAIT) {
                buffer[expected % SLOTS] = null; // give up on this one
            } else {
                return;
            }
            expected = (expected + 1) & 0xFFFF;
            ahead--;
            if (ahead < 0) {
                ahead = 0;
                if (buffer[expected % SLOTS] == null) {
                    return;
                }
            }
        }
    }
}
