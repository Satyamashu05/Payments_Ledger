# ---------- Stage 1: build the ops console (React + TypeScript) ----------
FROM node:24.24.0-alpine AS console
WORKDIR /console

COPY console/package.json console/package-lock.json ./
RUN npm ci --no-audit --no-fund

COPY console/ ./
RUN npm run build

# ---------- Stage 2: build the jar (the console is served as its static files) ----------
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src

COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
RUN chmod +x mvnw && ./mvnw -q dependency:go-offline

COPY src/ src/
COPY --from=console /console/dist/ src/main/resources/static/
RUN ./mvnw -q package -DskipTests

# ---------- Stage 3: run the jar (Node and the JDK stay behind) ----------
FROM eclipse-temurin:21-jre
WORKDIR /app

RUN useradd --system --uid 1001 appuser
COPY --from=build /src/target/*.jar app.jar
USER appuser

EXPOSE 8081
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75"
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar app.jar"]