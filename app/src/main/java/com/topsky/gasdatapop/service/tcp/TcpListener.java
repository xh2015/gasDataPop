package com.topsky.gasdatapop.service.tcp;

public interface TcpListener {

    void onConnected();

    void onDisconnected();

    void onReceived(byte[] data);

    void onError(Exception e);
}