package android.util;
import java.io.*;
public final class AtomicFile {
    private final File file;
    public AtomicFile(File f){ file=f; }
    public File getBaseFile(){ return file; }
    public FileInputStream openRead() throws FileNotFoundException { return new FileInputStream(file); }
    public void delete(){ throw new AssertionError(); }
    public FileOutputStream startWrite(){ throw new AssertionError(); }
    public void finishWrite(FileOutputStream s){ throw new AssertionError(); }
    public void failWrite(FileOutputStream s){ throw new AssertionError(); }
}
