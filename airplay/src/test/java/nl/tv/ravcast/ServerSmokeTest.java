package nl.tv.ravcast;

import com.dd.plist.NSDictionary;
import com.dd.plist.PropertyListParser;
import com.github.serezhka.airplay.protocol.media.AudioStreamInfo;
import com.github.serezhka.airplay.protocol.media.VideoStreamInfo;
import com.github.serezhka.airplay.server.AirPlayConfig;
import com.github.serezhka.airplay.server.AirPlayServer;
import com.github.serezhka.airplay.server.Playback;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** Starts the receiver and asks GET /info the way a sender does first. */
public class ServerSmokeTest {

    @Test
    public void infoAnswers() throws Exception {
        AirPlayConfig config = new AirPlayConfig();
        config.setServerName("RavCast");
        config.setWidth(1920);
        config.setHeight(1080);
        config.setFps(60);
        config.setHlsEnabled(true);
        AirPlayServer server = new AirPlayServer(config, new Playback() {
            public void onVideoFormat(VideoStreamInfo v) { }
            public void onVideo(byte[] bytes) { }
            public void onVideoSrcDisconnect() { }
            public void onAudioFormat(AudioStreamInfo a) { }
            public void onAudio(byte[] bytes) { }
            public void onAudioSrcDisconnect() { }
        });
        server.start();
        assertTrue(server.getPort() > 0);
        try (Socket s = new Socket("127.0.0.1", server.getPort())) {
            OutputStream out = s.getOutputStream();
            out.write(("GET /info RTSP/1.0\r\nCSeq: 1\r\nX-Apple-Session-ID: 1\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            InputStream in = s.getInputStream();
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            while (!head.toString("US-ASCII").endsWith("\r\n\r\n")) head.write(in.read());
            String headers = head.toString("US-ASCII");
            assertTrue(headers, headers.startsWith("RTSP/1.0 200"));
            int len = Integer.parseInt(headers.replaceAll("(?s).*[Cc]ontent-[Ll]ength: *(\\d+).*", "$1"));
            byte[] body = in.readNBytes(len);
            NSDictionary info = (NSDictionary) PropertyListParser.parse(body);
            assertEquals("AppleTV3,2", info.get("model").toJavaObject());
            System.out.println(info.toXMLPropertyList().substring(0, 400));
        }
        server.stop();
    }
}
