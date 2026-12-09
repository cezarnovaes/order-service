FROM eclipse-temurin:25-jdk AS build
WORKDIR /src
COPY .mvn .mvn
COPY mvnw pom.xml ./
# Dependencies first: they change rarely, so this layer is usually cached
RUN chmod +x mvnw && ./mvnw -q -B dependency:go-offline
COPY src src
RUN ./mvnw -q -B -DskipTests package \
    && java -Djarmode=tools -jar target/order-service-*.jar extract --layers --destination /layers --launcher

FROM eclipse-temurin:25-jre-alpine
LABEL org.opencontainers.image.source=https://github.com/cezarnovaes/order-service
RUN adduser -D -H app
USER app
WORKDIR /app
COPY --from=build /layers/dependencies/ ./
COPY --from=build /layers/spring-boot-loader/ ./
COPY --from=build /layers/snapshot-dependencies/ ./
COPY --from=build /layers/application/ ./
EXPOSE 8080 9081
HEALTHCHECK --interval=5s --timeout=3s --start-period=120s --retries=12 \
    CMD wget -qO- http://localhost:9081/actuator/health/readiness || exit 1
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "org.springframework.boot.loader.launch.JarLauncher"]
