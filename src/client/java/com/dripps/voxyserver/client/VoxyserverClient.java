package com.dripps.voxyserver.client;

import net.fabricmc.api.ClientModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class VoxyserverClient implements ClientModInitializer {
    public static final Logger LOGGER = LoggerFactory.getLogger("VoxyServer-Client");

    @Override
    public void onInitializeClient() {
        ClientLodReceiver.register();
    }
}
