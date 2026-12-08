# 供 Hugging Face Spaces (Docker SDK) 使用的根目录 Dockerfile
# ---------- 阶段 1：构建 Spring Boot 后端 ----------
FROM eclipse-temurin:25-jdk AS build
WORKDIR /build

COPY backend/.mvn/ .mvn/
COPY backend/mvnw backend/pom.xml ./
RUN chmod +x mvnw

COPY backend/src/ src/
RUN ./mvnw -B package -DskipTests

# ---------- 阶段 2：运行时镜像（适配 Hugging Face Spaces 默认 7860 端口与非 root 运行） ----------
FROM eclipse-temurin:25-jre
WORKDIR /app

COPY --from=build /build/target/*.jar app.jar
RUN chmod 755 /app && chmod 644 /app/app.jar

ENV TZ=Asia/Shanghai
ENV PORT=7860
EXPOSE 7860
ENTRYPOINT ["java", "-Duser.timezone=Asia/Shanghai", "-Xmx512m", "-jar", "/app/app.jar"]
