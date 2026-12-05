# syntax=docker/dockerfile:1
# Build một web Vite của LaundryOS (customer-web, management-web hoặc kiosk) rồi phục vụ bằng nginx.
# Mã nguồn web lấy từ build context "app" (docker-compose.deploy.yml: additional_contexts).
# Chỉ chép các file cần cho `npm run build`, không kéo node_modules hay dist có sẵn trên máy.

FROM node:22-alpine AS build
WORKDIR /app
COPY --from=app package.json package-lock.json ./
RUN npm ci
COPY --from=app index.html vite.config.ts tsconfig.json tsconfig.app.json tsconfig.node.json ./
COPY --from=app public public
COPY --from=app src src

# Vite ghi các biến VITE_* vào bản build lúc build (không đổi được khi chạy container).
ARG VITE_API_BASE_URL=/api
ARG VITE_MANAGEMENT_URL=
ARG VITE_CUSTOMER_URL=
ENV VITE_API_BASE_URL=$VITE_API_BASE_URL \
    VITE_MANAGEMENT_URL=$VITE_MANAGEMENT_URL \
    VITE_CUSTOMER_URL=$VITE_CUSTOMER_URL
RUN npm run build

FROM nginx:1.27-alpine
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /app/dist /usr/share/nginx/html
EXPOSE 80
