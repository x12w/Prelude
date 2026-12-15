package android.content.res;
import java.io.*;
public class AssetManager {
    public InputStream open(String name) throws IOException {
        File folder=new File(System.getProperty("data"));
        if(name.equals("model.onnx"))
            return new FileInputStream(new File(System.getProperty("prediction","prediction"),"candidates.onnx"));
        if(name.equals("vocab.txt")) folder=new File(folder,"lm");
        if(name.equals("sentence.bin")||name.equals("shapes.tsv")||name.equals("classics.bin")||name.equals("chat-links.tsv")||name.equals("chat.tsv")||name.equals("incomplete.tsv")||name.equals("spellings.tsv")||name.equals("context.tsv")||name.equals("words.tsv")) folder=new File(System.getProperty("prediction","prediction"));
        if(name.startsWith("hwcnn")||name.equals("keys.onnx")) folder=new File(System.getProperty("models","android/models"));
        if(name.equals("emoji-en.tsv")||name.equals("emoji.tsv")||name.equals("emoji-catalog.tsv")||name.equals("emoji-readings.tsv")) folder=new File(System.getProperty("emoji","android/emoji"));
        return new FileInputStream(new File(folder,name));
    }
}
