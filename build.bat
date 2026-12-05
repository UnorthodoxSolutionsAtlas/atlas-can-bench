@echo off
rem Builds AtlasCanBench.jar with the JDK on the PATH (Java 22 or newer, e.g. the JDK 25 Atlas uses)
if exist out rmdir /s /q out
mkdir out
javac --release 22 -Xlint:-restricted -d out src\atlas\canbench\*.java || exit /b 1
jar --create --file AtlasCanBench.jar --manifest manifest.txt -C out . || exit /b 1
echo Built AtlasCanBench.jar
