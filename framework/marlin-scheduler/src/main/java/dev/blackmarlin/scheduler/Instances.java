package dev.blackmarlin.scheduler;

import java.net.InetAddress;
import java.util.UUID;

/** A name for this instance in lock records: the host name and a random suffix. */
final class Instances {

    private static final String ID = host() + "-" + UUID.randomUUID().toString().substring(0, 8);

    private Instances() {
    }

    static String id() {
        return ID;
    }

    private static String host() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "instance";
        }
    }
}
