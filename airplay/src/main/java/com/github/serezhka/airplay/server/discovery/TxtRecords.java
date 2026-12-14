package com.github.serezhka.airplay.server.discovery;

import java.util.LinkedHashMap;
import java.util.Map;

/** TXT records for the {@code _airplay._tcp} and {@code _raop._tcp} mDNS services. */
public final class TxtRecords {

    private TxtRecords() {
    }

    /** @param deviceId MAC-style id, {@code AA:BB:CC:DD:EE:FF} */
    public static Map<String, String> airPlay(String deviceId, boolean hlsEnabled, String pairingPublicKey) {
        Map<String, String> props = new LinkedHashMap<>();
        props.put("deviceid", deviceId);
        props.put("features", AdvertisedReceiver.featuresTxt(hlsEnabled));
        props.put("srcvers", AdvertisedReceiver.SOURCE_VERSION);
        props.put("flags", AdvertisedReceiver.MDNS_FLAGS);
        props.put("vv", Integer.toString(AdvertisedReceiver.VV));
        props.put("model", AdvertisedReceiver.MODEL);
        props.put("rhd", "5.6.0.0");
        props.put("pw", "false");
        props.put("pk", pairingPublicKey);
        return props;
    }

    public static Map<String, String> raop(boolean hlsEnabled, String pairingPublicKey) {
        Map<String, String> props = new LinkedHashMap<>();
        props.put("ch", "2");
        props.put("cn", "1,3");
        props.put("da", "true");
        props.put("et", "0,3,5");
        props.put("ek", "1");
        props.put("ft", AdvertisedReceiver.featuresTxt(hlsEnabled));
        props.put("am", AdvertisedReceiver.MODEL);
        props.put("md", "0,1,2");
        props.put("sr", "44100");
        props.put("ss", "16");
        props.put("sv", "false");
        props.put("sm", "false");
        props.put("tp", "UDP");
        props.put("txtvers", "1");
        props.put("sf", AdvertisedReceiver.MDNS_FLAGS);
        props.put("vs", AdvertisedReceiver.SOURCE_VERSION);
        props.put("vn", "65537");
        props.put("pk", pairingPublicKey);
        return props;
    }
}
