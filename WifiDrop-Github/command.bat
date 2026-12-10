@echo off
set JAVA_BIN=C:\Program Files\Eclipse Adoptium\jdk-8.0.514.1-hotspot\bin
set BUILD_TOOLS=C:\android-sdk\build-tools\25.0.3
set ANDROID_JAR=C:\android-sdk\platforms\android-16\android.jar

if not exist mykey.keystore (
    "%JAVA_BIN%\keytool.exe" -genkey -v -keystore mykey.keystore -alias wifidrop -keyalg RSA -sigalg SHA256withRSA -keysize 2048 -validity 10000 -storepass 123456 -keypass 123456 -dname "CN=Dev, OU=Dev, O=Dev, L=City, S=State, C=US"
)

echo [1/5] Packaging resources...
"%BUILD_TOOLS%\aapt.exe" package -f -m -J src -M AndroidManifest.xml -S res -I "%ANDROID_JAR%"

echo [2/5] Compiling Java...
"%JAVA_BIN%\javac.exe" -source 1.6 -target 1.6 -d obj -classpath "%ANDROID_JAR%" -sourcepath src src\com\volty\wifidrop2\*.java

echo [3/5] Converting to Dalvik bytecode...
"%JAVA_BIN%\java.exe" -Xmx256M -jar "%BUILD_TOOLS%\lib\dx.jar" --dex --output=bin\classes.dex obj

echo [4/5] Building unsigned APK...
if exist bin\unsigned.apk del /F /Q bin\unsigned.apk
if exist WiFiDrop.apk del /F /Q WiFiDrop.apk
"%BUILD_TOOLS%\aapt.exe" package -v -M AndroidManifest.xml -S res -I "%ANDROID_JAR%" -F bin\unsigned.apk bin

echo [5/5] Signing APK (Pure v1 for API 8-16)...
"%JAVA_BIN%\java.exe" -Xmx256M -jar "%BUILD_TOOLS%\lib\apksigner.jar" sign --ks mykey.keystore --ks-pass pass:123456 --key-pass pass:123456 --v1-signing-enabled true --v2-signing-enabled false --min-sdk-version 8 --out WiFiDrop.apk bin\unsigned.apk

echo.
echo Verify signature:
"%JAVA_BIN%\java.exe" -Xmx256M -jar "%BUILD_TOOLS%\lib\apksigner.jar" verify -v WiFiDrop.apk
pause
