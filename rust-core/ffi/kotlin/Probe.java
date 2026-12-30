package org.goydpi.probe;

import android.app.Instrumentation;
import android.os.Bundle;
import android.util.Log;
import org.goydpi.core.SmokeKt;

public final class Probe extends Instrumentation {
    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            SmokeKt.main();
            org.goydpi.core.ClientSmokeKt.testClientProxy();
            result.putString("goydpi", "PASS");
            finish(-1, result);
        } catch (Throwable failure) {
            result.putString("error", Log.getStackTraceString(failure));
            finish(0, result);
        }
    }
}
