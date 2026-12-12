package android.content;
import java.util.HashMap;
public class SharedPreferences {
    private final HashMap<String,Object> map=new HashMap<>();
    public String getString(String k,String d){return (String) map.getOrDefault(k,d);}
    public boolean getBoolean(String k,boolean d){return (Boolean) map.getOrDefault(k,d);}
    public int getInt(String k,int d){return (Integer)map.getOrDefault(k,d);}
    public SharedPreferences edit(){return this;}
    public SharedPreferences putString(String k,String v){map.put(k,v);return this;}
    public SharedPreferences putBoolean(String k,boolean v){map.put(k,v);return this;}
    public void apply(){}
}
