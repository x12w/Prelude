#!/bin/bash
# 官方新词清单验签/解析回归：用临时测试密钥签几份清单（正常、篡改、未知密钥、重复键），确认只有正常的能通过，
# 且正式公钥不接受测试签名。用法：android/jvmtest/official/run.sh <词包.tsv>
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd); SRC=$HERE/../../src; PACK=$(cd "$(dirname "$1")" && pwd)/$(basename "$1")
AJ=${ANDROID_JAR:-${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/lib/android-sdk}}/platforms/android-35/android.jar}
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
now=int(time.time()); version,n=map(int,body.split(b"\t")[1:3])
p=json.dumps({"channel":"beta","serial":1,"issued":now,"expires":now+86400,"minApp":1,"format":"PreludeWords1","version":version,"count":n,"size":len(body),"sha256":hashlib.sha256(body).hexdigest(),"revoked":[],"notes":"首个测试"},ensure_ascii=False,separators=(',',':')).encode()
open('good.json','w').write(env(p))
e=json.loads(env(p)); e['payload']=base64.b64encode(p.replace(b'"serial":1',b'"serial":9')).decode(); open('tamper.json','w').write(json.dumps(e))
open('unknown.json','w').write(env(p,'0000000000000000'))
open('dup.json','w').write(env(p[:-1]+b',"serial":2}'))
PY
mkdir cls
javac -nowarn -encoding UTF-8 -d cls -cp "$AJ:$HERE/../../build/ort-java8.jar:$HERE/../../build/autofill.jar" -sourcepath "$HERE/stub:$SRC:$HERE/../../build/gen" $HERE/stub/android/util/Base64.java $SRC/com/shurufa/ime/OfficialWords.java "$SRC/com/shurufa/ime/WordPack.java" "$HERE/OfficialProbe.java"
java -Dstdout.encoding=UTF-8 -cp "cls:$AJ" com.shurufa.ime.OfficialProbe "$PUB" "$KID" "$PACK"
