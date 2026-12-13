#!/bin/bash
# 官方新词清单验签/解析回归：用临时测试密钥签几份清单（正常、篡改、未知密钥、重复键），确认只有正常的能通过，
# 且正式公钥不接受测试签名。用法：android/jvmtest/official/run.sh <词包.tsv>
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd); SRC=$HERE/../../src; PACK=$(cd "$(dirname "$1")" && pwd)/$(basename "$1")
AJ=${ANDROID_JAR:-/usr/lib/android-sdk/platforms/android-23/android.jar}
W=$(mktemp -d); trap 'rm -rf "$W"' EXIT; cd $W
openssl ecparam -name prime256v1 -genkey -noout | openssl pkcs8 -topk8 -nocrypt -out key.pem
PUB=$(openssl pkey -in key.pem -pubout -outform DER | base64 -w0)
KID=$(openssl pkey -in key.pem -pubout -outform DER | sha256sum | cut -c1-16)
python3 - "$PACK" "$KID" <<'PY'
import json,base64,hashlib,subprocess,time,sys
body=open(sys.argv[1],'rb').read(); kid=sys.argv[2]
def env(p,k=kid):
    sig=subprocess.run(['openssl','dgst','-sha256','-sign','key.pem'],input=p,capture_output=True,check=True).stdout
    return json.dumps({"keyId":k,"payload":base64.b64encode(p).decode(),"signature":base64.b64encode(sig).decode()})
now=int(time.time()); n=int(body.split(b'\t')[2])
p=json.dumps({"channel":"beta","serial":1,"issued":now,"expires":now+86400,"minApp":1,"format":"PreludeWords1","version":1,"count":n,"size":len(body),"sha256":hashlib.sha256(body).hexdigest(),"revoked":[],"notes":"首个测试"},ensure_ascii=False,separators=(',',':')).encode()
open('good.json','w').write(env(p))
e=json.loads(env(p)); e['payload']=base64.b64encode(p.replace(b'"serial":1',b'"serial":9')).decode(); open('tamper.json','w').write(json.dumps(e))
open('unknown.json','w').write(env(p,'0000000000000000'))
open('dup.json','w').write(env(p[:-1]+b',"serial":2}'))
PY
sed "s|a3da1d16c37c0126|$KID|; s|../Prelude-official-1.tsv|$PACK|; s|m.count==94|m.count==w0|; s|w.terms.size()==94|w.terms.size()==m.count|; s|terms.size()==94|terms.size()==m.count|" $HERE/OfficialProbe.java > OfficialProbe.java
sed -i 's|ok(m.channel.equals("beta")\&\&m.serial==1\&\&m.version==1\&\&m.count==w0|int w0=m.count; ok(m.channel.equals("beta")\&\&m.serial==1\&\&m.version==1|' OfficialProbe.java
mkdir cls
javac -nowarn -encoding UTF-8 -d cls -cp "$AJ:$HERE/../../build/ort-java8.jar" -sourcepath "$HERE/stub:$SRC:$HERE/../../build/gen" $HERE/stub/android/util/Base64.java $SRC/com/shurufa/ime/OfficialWords.java $SRC/com/shurufa/ime/WordPack.java OfficialProbe.java 2>&1 | grep -v "Picked up\|^Note" || true
java -Dstdout.encoding=UTF-8 -cp cls com.shurufa.ime.OfficialProbe "$PUB"
