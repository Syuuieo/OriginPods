package com.originpods.app.runtime.ipc;

import android.os.Bundle;
import com.originpods.app.runtime.ipc.IOriginPodsCallback;

interface IOriginPodsBroker {
    void register(IOriginPodsCallback callback);
    boolean sendControl(in Bundle request);
    oneway void publishState(IOriginPodsCallback publisher, in Bundle state);
    oneway void publishLog(in Bundle entry);
}
