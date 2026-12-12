FROM node:22-alpine AS ui
WORKDIR /ui
COPY web/package*.json ./
RUN npm ci --no-audit
COPY web/ .
RUN npm run build && cp index.html style.css dist/
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
COPY src/ src/
COPY --from=ui /ui/dist/ src/main/resources/static/
RUN mvn -B -ntp -Dmaven.test.skip=true package
FROM eclipse-temurin:21-jre
RUN mkdir /data && chown 10001:10001 /data
COPY --from=build /build/target/app.jar /app.jar
USER 10001
ENTRYPOINT ["java","-Xmx384m","-jar","/app.jar"]
