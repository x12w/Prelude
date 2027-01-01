package android.content.res;
import java.io.*;
public class AssetManager {
    public static final java.util.Set<String> opened=java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
    public static volatile String unavailable;
    public InputStream open(String name) throws IOException {
        opened.add(name);
        if (name.equals(unavailable)) throw new IOException("unavailable");
        File folder=new File(System.getProperty("data"));
        if (name.equals("rare-characters.tsv")) folder=new File(".");
        if(name.equals("model.onnx"))
            return new FileInputStream(new File(System.getProperty("prediction","prediction"),"candidates.onnx"));
        if(name.equals("vocab.txt")) folder=new File(folder,"lm");
        if(name.equals("frequency-zh.bin")||name.equals("common.tsv")||name.equals("exact-zh.bin")||name.equals("hand-readings.tsv")||name.equals("rare.tsv")||name.equals("spoken.bin")||name.equals("dialogue-zh.bin")||name.equals("fields-zh.bin")||name.equals("semantic-zh.bin")||name.equals("topics-zh.bin")||name.equals("dialogue-next.bin")||name.equals("dialogue-split.onnx")||name.equals("chat-spellings.bin")||name.equals("aligned-zh.bin")||name.equals("nine-initials.bin")||name.equals("nine-order.bin")||name.equals("nine-phrases.bin")||name.equals("nine-short.bin"))
            folder=new File(System.getProperty("prediction","prediction"));
        if(name.equals("en-slots.bin")) folder=new File(System.getProperty("models","android/models"));
        if(name.startsWith("daily-")||name.equals("sentence.bin")||name.equals("shapes.tsv")||name.equals("strokes.tsv")||name.equals("classics.bin")||name.equals("chat-links.tsv")||name.equals("chat.tsv")||name.equals("incomplete.tsv")||name.equals("spellings.tsv")||name.equals("context.tsv")||name.equals("words.tsv")) folder=new File(System.getProperty("prediction","prediction"));
        if(name.startsWith("hwcnn")||name.equals("keys.onnx")) folder=new File(System.getProperty("models","android/models"));
        if(name.equals("emoji-en.tsv")||name.equals("emoji.tsv")||name.equals("emoji-catalog.tsv")||name.equals("emoji-readings.tsv")) folder=new File(System.getProperty("emoji","android/emoji"));
        return new FileInputStream(new File(folder,name));
    }
}
