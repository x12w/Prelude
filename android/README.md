# 安卓测试版

临时方案：引擎是 `engine/`（Rust）的 Java 移植（算法一致，JVM 上复测 600 句结果与 Rust 版完全相同），
神经重排用 ONNX Runtime Android 1.20（Java 8 字节码版本，便于 dx 处理）。
正式版将用 NDK 编译 Rust 引擎并通过 JNI 调用，届时删除 Java 移植。

构建（不需要 Gradle/NDK）：
```bash
sudo apt install android-sdk android-sdk-platform-23 aapt zipalign apksigner dalvik-exchange
curl -LO https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/1.20.0/onnxruntime-android-1.20.0.aar
./build.sh ../data onnxruntime-android-1.20.0.aar   # 产物 build/shurufa-test.apk
```

JVM 校验：见 `jvmtest/EvalJvm.java`。
