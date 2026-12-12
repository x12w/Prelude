package android.content.res;
import java.io.*;
public class AssetManager {
    public InputStream open(String name) throws IOException {
        File folder=new File(System.getProperty("data"));
        if(name.equals("model.onnx")||name.equals("vocab.txt")) folder=new File(folder,"lm");
        return new FileInputStream(new File(folder,name));
    }
}
