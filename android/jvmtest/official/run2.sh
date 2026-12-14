#!/bin/bash
# 词包 v2 合并 + 模型清单回归。参考实现照抄 server/words/publish.py 的 snapshot / make_delta。
# 用法：android/jvmtest/official/run2.sh
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd); SRC=$HERE/../../src
AJ=${ANDROID_JAR:-${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/lib/android-sdk}}/platforms/android-35/android.jar}
W=$(mktemp -d); trap 'rm -rf "$W"' EXIT; cd $W
openssl ecparam -name prime256v1 -genkey -noout | openssl pkcs8 -topk8 -nocrypt -out key.pem
PUB=$(openssl pkey -in key.pem -pubout -outform DER | base64 -w0)
KID=$(openssl pkey -in key.pem -pubout -outform DER | sha256sum | cut -c1-16)
python3 - "$KID" <<'PY'
import json,base64,hashlib,subprocess,time,sys
kid=sys.argv[1]
def snapshot(version, rows):
    return (f"PreludeWords2\t{version}\t{len(rows)}\n" + "".join(
        f"{w}\t{r}\t{weight}\t{since}\n" for (r, w), (weight, since) in sorted(rows.items()))).encode()
def make_delta(old, new):
    lines = [f"-{w}\t{r}\n" for r, w in sorted(set(old) - set(new))]
    lines += [f"+{w}\t{r}\t{v[0]}\t{v[1]}\n" for (r, w), v in sorted(new.items()) if old.get((r, w)) != v]
    return "".join(lines).encode()
v1={("ban wei","班味"):(60,1),("ying kong","硬控"):(55,1),("chi gu","吃谷"):(40,1),("zhi jia","智驾"):(30,1),("a ba","阿爸"):(10,1),("da zi","搭子"):(50,1)}
v2=dict(v1); del v2[("chi gu","吃谷")]; v2[("ying kong","硬控")]=(70,1); v2[("xin zhi","新质")]=(45,2)
v3=dict(v2); v3[("chi gu","吃谷")]=(42,1); v3[("ci tiao","词条")]=(20,3)
for i,v in ((1,v1),(2,v2),(3,v3)): open(f"full{i}.tsv","wb").write(snapshot(i,v))
open("d12.tsv","wb").write(make_delta(v1,v2)); open("d23.tsv","wb").write(make_delta(v2,v3))
def env(p,k=kid):
    sig=subprocess.run(['openssl','dgst','-sha256','-sign','key.pem'],input=p,capture_output=True,check=True).stdout
    return json.dumps({"keyId":k,"payload":base64.b64encode(p).decode(),"signature":base64.b64encode(sig).decode()})
now=int(time.time())
app={"format":"PreludeApp1","channel":"beta","serial":3,"package":"com.shurufa.ime","minSdk":26,
     "versionCode":43,"versionName":"0.1.42","expires":now+86400,"size":1024,"sha256":"a"*64,"certSha256":"b"*64}
open("app-good.json","w").write(env(json.dumps(app).encode()))
def model(**kw):
    m={"channel":"beta","serial":2,"issued":now,"expires":now+86400,"notes":"","revoked":[],
       "format":"PreludeModel1","version":2,"kind":"rerank","arch":"tinylm-onnx-1","minApp":42,"maxApp":0,
       "files":[{"name":"model.onnx","sha256":"a"*64,"size":1000},{"name":"vocab.txt","sha256":"b"*64,"size":100}],
       "wordsBaseline":{"version":3},"metrics":{"evalSet":"UD","sentenceTop1":0.37,"delta":-1.5e-8}}
    m.update(kw); return json.dumps(m,ensure_ascii=False).encode()
open("model-good.json","w").write(env(model()))
open("model-arch.json","w").write(env(model(arch="other")))
open("model-files.json","w").write(env(model(files=[{"name":"model.onnx","sha256":"a"*64,"size":1000}])))
open("model-expired.json","w").write(env(model(expires=now-10)))
open("model-chan.json","w").write(env(model(channel="stable")))
open("model-float-version.json","w").write(env(model(version=2.0)))
open("model-large-version.json","w").write(env(model(version=2**32+2)))
PY
mkdir cls
javac -nowarn -encoding UTF-8 -d cls -cp "$AJ:$HERE/../../build/ort-java8.jar:$HERE/../../build/autofill.jar" -sourcepath "$HERE/stub:$SRC:$HERE/../../build/gen" \
  $HERE/stub/android/util/Base64.java $SRC/com/shurufa/ime/{OfficialWords,WordPack,ModelUpdates}.java $HERE/{V2Probe,DownloadTests}.java
java -Dstdout.encoding=UTF-8 -cp "cls:$AJ" com.shurufa.ime.V2Probe "$PUB" "$KID"
