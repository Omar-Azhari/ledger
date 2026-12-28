# syntax=docker/dockerfile:1
# Builds the static React bundle, then serves it from nginx, which also proxies /api to the API
# container so session and CSRF cookies stay same-origin. Build context: web/
FROM node:24-alpine AS build
WORKDIR /web
COPY package.json package-lock.json ./
RUN npm ci --no-audit --no-fund --ignore-scripts
COPY . .
# Type-check the app and bundle it. (The e2e and tooling configs are checked in CI, not here.)
RUN npx tsc -p tsconfig.app.json --noEmit && npx vite build

FROM nginx:1.29-alpine
COPY --from=build /web/dist /usr/share/nginx/html
COPY nginx.conf /etc/nginx/conf.d/default.conf
EXPOSE 8080
