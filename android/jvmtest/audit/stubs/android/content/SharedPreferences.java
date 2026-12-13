package android.content;
import java.util.HashMap;
public class SharedPreferences {
    public interface OnSharedPreferenceChangeListener {
        void onSharedPreferenceChanged(SharedPreferences preferences, String key);
    }
    private OnSharedPreferenceChangeListener listener;
    public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {listener=l;}
    public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) {if(listener==l) listener=null;}
    private void put(String key, Object value) {
        Object old=map.put(key,value);
        if(listener!=null && !value.equals(old)) listener.onSharedPreferenceChanged(this,key);
    }
    private final HashMap<String,Object> map=new HashMap<>();
    public String getString(String k,String d){return (String) map.getOrDefault(k,d);}
    public boolean getBoolean(String k,boolean d){return (Boolean) map.getOrDefault(k,d);}
    public long getLong(String k,long d){return (Long)map.getOrDefault(k,d);}
    public SharedPreferences putLong(String k,long v){put(k,v);return this;}
    public int getInt(String k,int d){return (Integer)map.getOrDefault(k,d);}
    public SharedPreferences putInt(String k,int v){put(k,v);return this;}
    public SharedPreferences edit(){return this;}
    public SharedPreferences putString(String k,String v){put(k,v);return this;}
    public SharedPreferences putBoolean(String k,boolean v){put(k,v);return this;}
    public void apply(){}
}
