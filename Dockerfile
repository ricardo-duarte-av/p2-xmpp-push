# The jar is platform independent, so build it once on the native build platform
# even when producing images for other architectures.
FROM --platform=$BUILDPLATFORM maven:3-eclipse-temurin-25 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -B -q dependency:go-offline
COPY src ./src
RUN mvn -B package && cp target/p2-*.jar /p2.jar

FROM eclipse-temurin:25-jre
COPY --from=build /p2.jar /opt/p2/p2.jar
USER 1000:1000
ENTRYPOINT ["java", "--enable-native-access=ALL-UNNAMED", "-jar", "/opt/p2/p2.jar"]
CMD ["-c", "/etc/p2/config.json"]
