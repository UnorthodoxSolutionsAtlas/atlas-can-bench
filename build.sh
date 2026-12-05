#!/bin/sh
# Builds AtlasCanBench.jar with the JDK on the PATH (Java 22 or newer, e.g. the JDK 25 Atlas uses)
set -e
rm -rf out && mkdir out
javac --release 22 -Xlint:-restricted -d out src/atlas/canbench/*.java
jar --create --file AtlasCanBench.jar --manifest manifest.txt -C out .
echo "Built AtlasCanBench.jar"
