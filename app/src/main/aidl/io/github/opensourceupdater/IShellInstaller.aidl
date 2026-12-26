package io.github.opensourceupdater;

import android.os.ParcelFileDescriptor;

interface IShellInstaller {
    String update(in ParcelFileDescriptor apk, long size, int userId) = 0;
    void destroy() = 16777114;
}
