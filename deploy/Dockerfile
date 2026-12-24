# The two images of the public demo. The build context is the root of the repository.
FROM node:22-alpine AS pages
WORKDIR /src
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY frontend ./
RUN VITE_PUBLIC_DEMO=true npm run build

FROM eclipse-temurin:25-jdk AS jar
WORKDIR /src
COPY backend ./
RUN MAVEN_OPTS=-Xmx512m sh ./mvnw -B -ntp -DskipTests package && mv target/KaiPay-*.jar /kaipay.jar

FROM eclipse-temurin:25-jre AS app
COPY --from=jar /kaipay.jar /app/kaipay.jar
USER 10001:10001
CMD ["java", "-Xmx320m", "-jar", "/app/kaipay.jar"]

FROM nginx:1.30.9-alpine AS web
COPY deploy/nginx/ /etc/nginx/
COPY deploy/pages /usr/share/nginx/pages
COPY deploy/test-visitor.sh /test-visitor.sh
COPY --from=pages /src/dist /usr/share/nginx/html
USER 101:101
