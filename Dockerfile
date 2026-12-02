FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /app
COPY pom.xml .
COPY src src
RUN printf '%s\n' '<settings><mirrors><mirror><id>google-central</id><mirrorOf>central</mirrorOf><url>https://maven-central.storage-download.googleapis.com/maven2</url></mirror></mirrors></settings>' > /tmp/maven-settings.xml
RUN mvn -s /tmp/maven-settings.xml -B package -DskipTests dependency:copy-dependencies -DincludeArtifactIds=ojdbc11
FROM tailscale/tailscale:v1.104.7 AS tailscale
FROM eclipse-temurin:17-jre-jammy AS java_runtime
COPY certs/supabase-root-2021.crt /tmp/supabase-root-2021.crt
RUN cp -L "$JAVA_HOME/lib/security/cacerts" /tmp/ibs-cacerts \
 && keytool -importcert -keystore /tmp/ibs-cacerts -storepass changeit -noprompt -alias supabase-root-2021 -file /tmp/supabase-root-2021.crt
FROM python:3.12-bookworm
ENV JAVA_HOME=/opt/java/openjdk
ENV PATH="/opt/java/openjdk/bin:${PATH}"
COPY --from=java_runtime /opt/java/openjdk /opt/java/openjdk
COPY --from=java_runtime /tmp/ibs-cacerts /tmp/ibs-cacerts
RUN rm -f "$JAVA_HOME/lib/security/cacerts" && mv /tmp/ibs-cacerts "$JAVA_HOME/lib/security/cacerts" && java -version && python3 -c "import socket, socketserver, threading, struct"
COPY --from=tailscale /usr/local/bin/tailscale /usr/local/bin/tailscale
COPY --from=tailscale /usr/local/bin/tailscaled /usr/local/bin/tailscaled
WORKDIR /app
COPY --from=build /app/target/banking-1.0.0.jar app.jar
COPY --from=build /app/target/classes/com/ibs/OracleProbe.class /app/probe/com/ibs/OracleProbe.class
COPY --from=build /app/target/dependency/ojdbc11*.jar /app/probe/
EXPOSE 8080
COPY oracle-relay.py /app/oracle-relay.py
COPY start.sh /app/start.sh
ENTRYPOINT ["/bin/sh","/app/start.sh"]
