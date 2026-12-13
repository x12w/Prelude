package com.shurufa.ime;
import java.nio.file.*;
public class OfficialProbe {
  static int n=0, bad=0;
  static void ok(boolean c,String m){n++; if(!c){bad++;System.out.println("FAIL "+m);}}
  public static void main(String[] a) throws Exception {
    String[][] keys={{"a3da1d16c37c0126", a[0]}};
    OfficialWords.Manifest m=OfficialWords.Manifest.verify(Files.readAllBytes(Paths.get("good.json")),keys);
    ok(m.channel.equals("beta")&&m.serial==1&&m.version==1&&m.count==94&&m.sha256.length()==64,"good fields");
    ok(m.notes.startsWith("首个"),"notes utf8");
    for(String f:new String[]{"tamper.json","unknown.json","dup.json"}){
      try{OfficialWords.Manifest.verify(Files.readAllBytes(Paths.get(f)),keys);ok(false,f+" accepted");}catch(java.io.IOException e){ok(true,f);System.out.println(f+" -> "+e.getMessage());}
    }
    try{OfficialWords.Manifest.verify(Files.readAllBytes(Paths.get("good.json")),OfficialWords.KEYS);ok(false,"test key accepted by release keys");}catch(java.io.IOException e){ok(true,"release");}
    byte[] pack=Files.readAllBytes(Paths.get("../Prelude-official-1.tsv"));
    WordPack w=WordPack.parse(pack);
    ok(w.terms.size()==94 && WordPack.sha256(pack).equals(m.sha256),"pack parse+sha");
    WordPack local=WordPack.parse(pack);
    ok(WordPack.merge(WordPack.EMPTY,w)==w && WordPack.merge(local,w).terms.size()==94,"merge");
    System.out.println((bad==0?"PASS ":"FAIL ")+n+" assertions");
  }
}
