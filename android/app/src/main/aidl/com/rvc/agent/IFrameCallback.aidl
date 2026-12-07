package com.rvc.agent;

interface IFrameCallback {
    oneway void onFrame(in byte[] data, int flags);
    void onError(String message);
}
