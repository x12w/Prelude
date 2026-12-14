package android.content.res;
import java.io.*;
public class AssetManager {
    public InputStream open(String name) throws IOException {
        File folder=new File(System.getProperty("data"));
        if(name.equals("model.onnx")||name.equals("vocab.txt")) folder=new File(folder,"lm");
        if(name.equals("chat.tsv")||name.equals("incomplete.tsv")||name.equals("spellings.tsv")||name.equals("context.tsv")||name.equals("words.tsv")) folder=new File(System.getProperty("prediction","prediction"));
        if(name.startsWith("hwcnn")) folder=new File(System.getProperty("models","android/models"));
        if(name.equals("emoji.tsv")) folder=new File(System.getProperty("emoji","android/emoji"));
        return new FileInputStream(new File(folder,name));
    }
}
