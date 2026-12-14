package android.content.res;
import java.io.*;

/** 旧 APK 的测试不指定资源目录。新 APK 直接读取与正式构建共用的词包。 */
public final class AssetManager {
    public File root;
    public InputStream open(String name) throws IOException {
        if (root == null) throw new FileNotFoundException(name);
        return new FileInputStream(new File(root, name));
    }
}
