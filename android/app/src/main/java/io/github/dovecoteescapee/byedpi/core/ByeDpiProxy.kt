package io.github.dovecoteescapee.byedpi.core

/** JNI entry points exported by ByeDPIAndroid v1.2.0. */
internal class ByeDpiProxy {
    init {
        System.loadLibrary("byedpi")
    }

    external fun jniCreateSocketWithCommandLine(args: Array<String>): Int
    external fun jniStartProxy(fd: Int): Int
    external fun jniStopProxy(fd: Int): Int
}
