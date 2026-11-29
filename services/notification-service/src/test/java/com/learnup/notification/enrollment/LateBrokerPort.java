package com.learnup.notification.enrollment;

import java.io.IOException;
import java.net.BindException;
import java.net.ServerSocket;
import java.util.concurrent.ThreadLocalRandom;

final class LateBrokerPort {
    // Below the Linux default (32768-60999) and Windows default (49152-65535)
    // dynamic ranges: neither port-0 HTTP servers nor client source ports use these.
    private static final int FIRST_PORT = 20000;
    private static final int LAST_PORT = 29999;

    private LateBrokerPort() {}

    static int availablePort() {
        int portCount = LAST_PORT - FIRST_PORT + 1;
        int start = ThreadLocalRandom.current().nextInt(portCount);
        for (int index = 0; index < portCount; index++) {
            int port = FIRST_PORT + (start + index) % portCount;
            try (var socket = new ServerSocket(port)) {
                System.out.println("Late broker port: " + socket.getLocalPort());
                return socket.getLocalPort();
            } catch (BindException occupied) {
                // Check the next candidate; do not take over an occupied port.
            } catch (IOException failure) {
                throw new IllegalStateException("TEST_PORT_UNAVAILABLE", failure);
            }
        }
        throw new IllegalStateException("TEST_PORT_UNAVAILABLE: no free non-ephemeral port");
    }
}
