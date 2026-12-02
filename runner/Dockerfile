FROM maven:3.9.15-eclipse-temurin-21

ARG JUNIT_VERSION=1.12.2

RUN mkdir -p /opt/runner /run/codecraft /cache/m2 /workspace \
    && curl -fsSL "https://repo1.maven.org/maven2/org/junit/platform/junit-platform-console-standalone/${JUNIT_VERSION}/junit-platform-console-standalone-${JUNIT_VERSION}.jar" \
       -o /opt/runner/junit-platform-console-standalone.jar

COPY runner/HotTestDaemon.java runner/JunitForkRunner.java /tmp/runner-src/

# Compile daemon + fork runner into runner.jar and build AppCDS shared archive for fast L2 child JVM startup.
# NOTE: problems/ is intentionally NOT copied into this image; only offline hot-test containers mount /opt/problems read-only.
RUN mkdir -p /tmp/runner-classes /tmp/cds-warmup \
    && javac --release 21 -cp /opt/runner/junit-platform-console-standalone.jar -d /tmp/runner-classes \
       /tmp/runner-src/HotTestDaemon.java /tmp/runner-src/JunitForkRunner.java \
    && jar cf /opt/runner/runner.jar -C /tmp/runner-classes . \
    && printf 'import org.junit.jupiter.api.Assertions;\nimport org.junit.jupiter.api.Test;\npublic class WarmupTest { @Test void ok() { Assertions.assertEquals(1, 1); } }\n' > /tmp/cds-warmup/WarmupTest.java \
    && javac --release 21 -cp /opt/runner/junit-platform-console-standalone.jar -d /tmp/cds-warmup /tmp/cds-warmup/WarmupTest.java \
    && java -XX:TieredStopAtLevel=1 -Xmx256m \
       -XX:DumpLoadedClassList=/opt/runner/junit.classlist \
       -cp /opt/runner/junit-platform-console-standalone.jar:/opt/runner/runner.jar:/tmp/cds-warmup \
       JunitForkRunner WarmupTest \
    && java -Xshare:dump -XX:TieredStopAtLevel=1 -Xmx256m \
       -XX:SharedClassListFile=/opt/runner/junit.classlist \
       -XX:SharedArchiveFile=/opt/runner/junit-appcds.jsa \
       -cp /opt/runner/junit-platform-console-standalone.jar:/opt/runner/runner.jar \
    && test -s /opt/runner/junit-appcds.jsa \
    && rm -rf /tmp/runner-src /tmp/runner-classes /tmp/cds-warmup /opt/runner/junit.classlist

# Non-root runtime user
RUN useradd -m -u 10001 -s /bin/bash runner \
    && chown -R runner:runner /run/codecraft /cache /workspace

USER runner
WORKDIR /workspace
ENTRYPOINT []
ENV MAVEN_CONFIG=/cache/m2
ENV MAVEN_OPTS="-Dmaven.repo.local=/cache/m2"
CMD ["java", "-Xmx384m", "-cp", "/opt/runner/runner.jar", "HotTestDaemon", "--sock", "/run/codecraft/test.sock"]
