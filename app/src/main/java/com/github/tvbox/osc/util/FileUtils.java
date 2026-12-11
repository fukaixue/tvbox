package com.github.tvbox.osc.util;

import android.text.TextUtils;
import com.github.tvbox.osc.base.App;
import dalvik.system.DexClassLoader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 最小桩：仅 catvod 引擎（JarLoader 等）用到的文件/加载方法。 */
public class FileUtils {

    public static String getCachePath() {
        return new File(App.getInstance().getCacheDir(), "catvod").getAbsolutePath();
    }

    /** JarLoader 用：从本地 jar 文件加载指定类。 */
    public static String loadModule(String name) {
        try {
            File jar = new File(name);
            if (!jar.exists()) return null;
            File dir = new File(getCachePath(), "dex");
            if (!dir.exists()) dir.mkdirs();
            DexClassLoader loader = new DexClassLoader(jar.getAbsolutePath(),
                dir.getAbsolutePath(), null, App.getInstance().getClassLoader());
            return name;
        } catch (Throwable th) {
            LOG.e("loadModule:" + th);
            return null;
        }
    }

    public static boolean isWeekAgo(File file) {
        try {
            SimpleDateFormat format = new SimpleDateFormat("yyyyMMdd", Locale.getDefault());
            String oldDay = format.format(new Date(file.lastModified()));
            String nowDay = format.format(new Date());
            return !oldDay.equals(nowDay);
        } catch (Throwable th) {
            return true;
        }
    }

    public static void setCacheByte(String name, byte[] data) {
        try {
            File f = new File(getCachePath(), name);
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            FileOutputStream out = new FileOutputStream(f);
            out.write(data);
            out.close();
        } catch (Throwable th) {
            LOG.e("setCacheByte:" + th);
        }
    }

    public static byte[] getCacheByte(String name) {
        try {
            File f = new File(getCachePath(), name);
            if (!f.exists()) return null;
            FileInputStream in = new FileInputStream(f);
            byte[] data = new byte[(int) f.length()];
            int read = in.read(data);
            in.close();
            return read > 0 ? data : null;
        } catch (Throwable th) {
            return null;
        }
    }

    public static void saveLocal(SimpleDateFormat format, String name, String data) {
        setCacheByte(name, data != null ? data.getBytes() : new byte[0]);
    }

    public static String readLocal(SimpleDateFormat format, String name) {
        byte[] data = getCacheByte(name);
        return data == null ? null : new String(data);
    }

    public static boolean isEmptyPath(String path) {
        return TextUtils.isEmpty(path);
    }
}
