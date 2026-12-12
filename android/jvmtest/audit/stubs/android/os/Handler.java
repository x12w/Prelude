package android.os;
import java.util.concurrent.ConcurrentLinkedQueue;
public class Handler {
    static final ConcurrentLinkedQueue<Runnable> main=new ConcurrentLinkedQueue<>(), timers=new ConcurrentLinkedQueue<>();
    public Handler(Looper l){}
    public void post(Runnable r){main.add(r);}
    public void postDelayed(Runnable r,long ms){timers.add(r);}
    public void removeCallbacks(Runnable r){timers.remove(r);main.remove(r);}
    public static void drain(){Runnable r;while((r=main.poll())!=null)r.run();}
    public static void expire(){Runnable r;while((r=timers.poll())!=null)r.run();}
}
