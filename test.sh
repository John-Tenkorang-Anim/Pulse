#!/bin/bash
set -e

JUNIT_JAR="src/lib/junit-platform-console-standalone-1.10.0.jar"
if [ ! -f "$JUNIT_JAR" ]; then
    echo "==> Downloading JUnit Standalone..."
    mkdir -p src/lib
    curl -fsSL -o "$JUNIT_JAR.tmp" "https://repo.maven.apache.org/maven2/org/junit/platform/junit-platform-console-standalone/1.10.0/junit-platform-console-standalone-1.10.0.jar"
    mv "$JUNIT_JAR.tmp" "$JUNIT_JAR"
fi

echo "==> Cleaning old test output..."
rm -rf out-test

echo "==> Compiling source and test files..."
mkdir -p out-test
javac -cp "src/lib/sqlite-jdbc-3.53.0.0.jar:$JUNIT_JAR" -d out-test \
  $(find src -name "*.java") \
  $(find test -name "*.java")

echo "==> Running Tests..."
java -jar "$JUNIT_JAR" \
  --class-path "out-test:src/lib/sqlite-jdbc-3.53.0.0.jar" \
  --scan-class-path
