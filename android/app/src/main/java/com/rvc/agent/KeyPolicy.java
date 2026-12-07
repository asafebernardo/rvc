package com.rvc.agent;

final class KeyPolicy {
    private KeyPolicy() {}

    static boolean allowed(int code) {
        if (code >= 29 && code <= 54) return true;
        return switch (code) {
            case 4, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 19, 20, 21, 22, 61, 62, 66, 67, 111, 279 -> true;
            default -> false;
        };
    }
}
