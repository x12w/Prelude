package android.content;
import java.io.*;
import android.content.res.AssetManager;
public class Context {
    public Context getApplicationContext(){return this;}
    public static final String CLIPBOARD_SERVICE="clipboard";
    public static final int MODE_PRIVATE=0;
    public ClipboardManager clipboardService = new ClipboardManager();
    public SharedPreferences prefs = new SharedPreferences();
    public AssetManager getAssets(){return new AssetManager();}
    public File getCacheDir(){return new File(getFilesDir(),"cache");}
    public File getFilesDir(){return new File(System.getProperty("sandbox"));}
    public SharedPreferences getSharedPreferences(String key,int mode){return prefs;}
    public Object getSystemService(String key){return clipboardService;}
    public void startActivity(Intent i){}
    private final android.content.res.Resources res = new android.content.res.Resources();
    public android.content.res.Resources getResources() { return res; }
}
