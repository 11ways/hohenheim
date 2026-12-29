package be.elevenways.hohenheim;

import be.elevenways.zenit.client.ClientZenitRuntime;
import be.elevenways.zenit.common.Zenit;

/**
 * Browser entry point for Hohenheim. TeaVM compiles this to /cms.js.
 * Models register at class-load (generated BlastAutoLoadInit) and plumage's
 * terminal bridge installs itself at class-load too -- no manual registration
 * here. Record sources are the server's alone.
 */
public class ClientMain {

    public static void main(String[] args) throws Exception {
        // The stats channel must be registered before the Stats tag opens a link.
        HohenheimChannels.init();
        ClientZenitRuntime.main(null);
        Zenit.ROOT_STAGE.launch();
    }
}
