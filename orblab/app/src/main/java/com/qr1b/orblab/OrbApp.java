package com.qr1b.orblab;

import android.app.Application;
import android.content.Context;

import com.chaquo.python.PyObject;
import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;

/** Starts Python and the strategy engine once per app process, off the main thread. */
public class OrbApp extends Application {
    private static volatile PyObject engine;
    private static final Object LOCK = new Object();

    @Override
    public void onCreate() {
        super.onCreate();
        final Context app = getApplicationContext();
        new Thread(() -> engine(app), "orb-python-start").start();
    }

    /** The orb_android Python module, ready to use. Blocks until Python has started. */
    static PyObject engine(Context c) {
        PyObject e = engine;
        if (e != null) return e;
        synchronized (LOCK) {
            if (engine == null) {
                if (!Python.isStarted()) Python.start(new AndroidPlatform(c.getApplicationContext()));
                PyObject m = Python.getInstance().getModule("orb_android");
                m.callAttr("init", c.getFilesDir().getAbsolutePath(), new KeyVault());
                engine = m;
            }
            return engine;
        }
    }
}
