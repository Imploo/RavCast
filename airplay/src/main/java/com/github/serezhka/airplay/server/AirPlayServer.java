package com.github.serezhka.airplay.server;

import com.github.serezhka.airplay.protocol.pairing.PairingIdentity;
import com.github.serezhka.airplay.server.internal.ControlServer;

/** AirPlay receiver without discovery: the host app advertises {@link #getPort()} via mDNS. */
public class AirPlayServer {

    private final PairingIdentity identity;
    private final ControlServer controlServer;

    public AirPlayServer(AirPlayConfig airPlayConfig, Playback airPlayConsumer) {
        this(airPlayConfig, airPlayConsumer, PairingIdentity.generate());
    }

    public AirPlayServer(AirPlayConfig airPlayConfig, Playback airPlayConsumer, PairingIdentity identity) {
        this.identity = identity;
        controlServer = new ControlServer(airPlayConfig, airPlayConsumer, identity);
    }

    public void start() throws Exception {
        controlServer.start();
    }

    public int getPort() {
        return controlServer.getPort();
    }

    public String publicKeyHex() {
        return identity.publicKeyHex();
    }

    public void stop() {
        controlServer.stop();
    }
}
