import com.shurufa.ime.*;
import java.io.*;
public class WubiTest {
    public static void main(String[] a) throws Exception {
        WubiTable t = new WubiTable();
        long t0 = System.currentTimeMillis();
        t.load(new FileInputStream(a[0]));
        System.out.println("加载 " + (System.currentTimeMillis() - t0) + "ms");
        for (String c : new String[]{"g", "gg", "wq", "wqvb", "aaaa", "sghg", "tfn", "ggll"}) {
            long t1 = System.nanoTime();
            StringBuilder b = new StringBuilder(c + " (" + t.exactCount(c) + "): ");
            for (WubiTable.Item it : t.lookup(c, 8)) b.append(it.text).append(it.rest.isEmpty() ? "" : "~" + it.rest).append(' ');
            System.out.println(b + String.format(" %.1fms", (System.nanoTime() - t1) / 1e6));
        }
    }
}
