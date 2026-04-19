#!/bin/bash
set -e

echo "==> Cleaning old output..."
rm -rf out pulse-server.jar

echo "==> Compiling Java sources..."
mkdir -p out
javac -cp "src/lib/sqlite-jdbc-3.53.0.0.jar" -d out $(find src -name "*.java")

echo "==> Extracting SQLite JDBC driver..."
cd out
jar xf ../src/lib/sqlite-jdbc-3.53.0.0.jar
rm -rf META-INF  # Remove JDBC signature files and MANIFEST so they don't conflict

echo "==> Writing MANIFEST.MF..."
mkdir -p META-INF
cat > META-INF/MANIFEST.MF <<EOF
Manifest-Version: 1.0
Main-Class: src.pulse.Main
EOF

echo "==> Creating Fat JAR..."
jar cvfm ../pulse-server.jar META-INF/MANIFEST.MF * > /dev/null
cd ..

echo "==> Build successful! pulse-server.jar created."
echo "==> Run with: java -jar pulse-server.jar config.txt"
