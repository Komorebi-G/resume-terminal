# 发布构建使用 R8；SSH/JCA provider 通过反射加载算法，需要保留。

# sshj / BouncyCastle：保留，避免反射相关问题
-keep class net.schmizz.sshj.** { *; }
-dontwarn net.schmizz.sshj.**
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**
-keep class net.i2p.crypto.eddsa.** { *; }
-dontwarn net.i2p.crypto.eddsa.**
-dontwarn org.slf4j.**

# 终端解析与绘制由代码直接引用，交给 R8 优化。
