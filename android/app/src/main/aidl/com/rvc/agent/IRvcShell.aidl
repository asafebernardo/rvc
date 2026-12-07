package com.rvc.agent;

import com.rvc.agent.IFrameCallback;

interface IRvcShell {
    void destroy() = 16777114;
    void exit() = 1;
    boolean prepare(int width, int height, int dpi) = 2;
    boolean launch(String component) = 3;
    void touch(int action, float x, float y) = 4;
    void key(int keyCode) = 5;
    void text(String value) = 6;
    void requestKeyFrame() = 7;
    void closeDisplay() = 8;
    void setCallback(IFrameCallback cb) = 9;
    int displayId() = 10;
    int uid() = 11;
}
