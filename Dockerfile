# 运行镜像：本地先用 mvn 打包，再 docker-compose build
FROM eclipse-temurin:21-jre

WORKDIR /app
COPY target/power-collector-0.1.0.jar app.jar

EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
