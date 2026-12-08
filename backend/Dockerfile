# ---------- 阶段 1：使用 Maven Wrapper 编译打包 ----------
FROM eclipse-temurin:25-jdk AS build
WORKDIR /app

COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
RUN chmod +x mvnw

# 先复制源码并打包（跳过测试以加快云端构建速度）
COPY src/ src/
RUN ./mvnw -B package -DskipTests

# ---------- 阶段 2：精简运行时镜像（适配 Render 免费版 512MB 内存） ----------
FROM eclipse-temurin:25-jre
WORKDIR /app
COPY --from=build /app/target/*.jar app.jar

ENV TZ=Asia/Shanghai
EXPOSE 8080
ENTRYPOINT ["java", "-Duser.timezone=Asia/Shanghai", "-Xmx384m", "-XX:+UseSerialGC", "-jar", "app.jar"]
