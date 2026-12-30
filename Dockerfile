# The jar is platform independent, so build it once on the native build platform
# even when producing images for other architectures.
FROM --platform=$BUILDPLATFORM maven:3-eclipse-temurin-25 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -B -q dependency:go-offline
COPY src ./src
RUN mvn -B package && cp target/p2-*.jar /p2.jar && mkdir /p2-data

FROM eclipse-temurin:25-jre
COPY --from=build /p2.jar /opt/p2/p2.jar
# SQLite database location (the default dbUrl); mount a volume here.
COPY --from=build --chown=1000:1000 /p2-data /var/lib/p2
USER 1000:1000
VOLUME /var/lib/p2
# The flags silence JVM warnings from Conscrypt (native access) and sql2o (sun.misc.Unsafe).
ENTRYPOINT ["java", "--enable-native-access=ALL-UNNAMED", "--sun-misc-unsafe-memory-access=allow", "-jar", "/opt/p2/p2.jar"]
CMD ["-c", "/etc/p2/config.json"]
