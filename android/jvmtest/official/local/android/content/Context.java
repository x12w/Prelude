package android.content;
import java.io.File;
import java.lang.reflect.*;
import java.util.*;

/** 独立的首选项文件，模拟 Editor 的暂存和原子提交，不能在 apply 之前读到刚写入的键。 */
public final class Context {
    public static final int MODE_PRIVATE = 0;
    public static final String CONNECTIVITY_SERVICE = "connectivity", JOB_SCHEDULER_SERVICE = "jobs";
    private final File root;
    private final Map<String, SharedPreferences> prefs = new HashMap<>();
    public final android.net.ConnectivityManager connectivity = new android.net.ConnectivityManager();
    public Context(File root) { this.root=root; root.mkdirs(); }
    public File getFilesDir() { return root; }
    /** 与 Android 一样和 files 同级，不混入用户文件；首次取用时才建立。root 须是测试临时目录的子目录。 */
    public File getCacheDir() {
        File cache=new File(root.getParentFile(), root.getName()+"-cache");
        cache.mkdirs();
        return cache;
    }
    public Object getSystemService(String name) { return connectivity; }
    private final android.content.res.AssetManager assets = new android.content.res.AssetManager();
    public android.content.res.AssetManager getAssets() { return assets; }
    public Context getApplicationContext() { return this; }
    public android.content.ContentResolver getContentResolver() { throw new AssertionError(); }
    public synchronized SharedPreferences getSharedPreferences(String name, int mode) {
        if (!prefs.containsKey(name)) prefs.put(name, new Prefs().instance());
        return prefs.get(name);
    }
    // Like Android, expose the in-memory change even if the disk write fails.
    public boolean failNextCommit;
    final class Prefs implements InvocationHandler {
        final Map<String,Object> data=new HashMap<>();
        SharedPreferences instance() {
            return (SharedPreferences) Proxy.newProxyInstance(Context.class.getClassLoader(),
                    new Class[]{SharedPreferences.class}, this);
        }
        public synchronized Object invoke(Object thiz, Method method, Object[] args) {
            String name=method.getName();
            if (name.equals("getAll")) return new HashMap<>(data);
            if (name.equals("contains")) return data.containsKey(args[0]);
            if (name.startsWith("get")) return data.getOrDefault(args[0],args[1]);
            if (!name.equals("edit")) throw new AssertionError(name);
            Map<String,Object> staged=new HashMap<>();
            return Proxy.newProxyInstance(Context.class.getClassLoader(), new Class[]{SharedPreferences.Editor.class},
                    (editor,m,a)->{
                        String op=m.getName();
                        if (op.startsWith("put")) staged.put((String)a[0],a[1]);
                        else if (op.equals("remove")) staged.put((String)a[0],null);
                        else if (op.equals("apply") || op.equals("commit")) {
                            synchronized (Prefs.this) {
                                staged.forEach((k,v)->{ if (v==null) data.remove(k); else data.put(k,v); });
                                staged.clear();
                                if (op.equals("commit") && failNextCommit) {
                                    failNextCommit=false;
                                    return false;
                                }
                            }
                            return true;
                        } else throw new AssertionError(op);
                        return editor;
                    });
        }
    }
}
