package com.runnershigh.service.studentnav;

import java.util.UUID;

final class NavIds {
    private NavIds() {
    }

    static String next(String prefix) {
        return prefix + "-" + UUID.randomUUID();
    }
}
