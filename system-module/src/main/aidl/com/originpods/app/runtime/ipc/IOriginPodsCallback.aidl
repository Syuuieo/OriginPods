package com.originpods.app.runtime.ipc;

import android.os.Bundle;

interface IOriginPodsCallback {
    oneway void onState(in Bundle state);
    oneway void onStateReset();
    boolean onControl(in Bundle request);
    oneway void onLog(in Bundle entry);
}
