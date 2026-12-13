# Build from the repo root: docker build -f server/Dockerfile .
FROM node:22-alpine AS build
WORKDIR /src
COPY shared/zdl/package.json shared/zdl/tsconfig.json shared/zdl/versions.json ./shared/zdl/
COPY shared/zdl/src ./shared/zdl/src
COPY shared/sync/package.json shared/sync/tsconfig.json ./shared/sync/
COPY shared/sync/src ./shared/sync/src
COPY server/package.json server/package-lock.json ./server/
WORKDIR /src/server
RUN npm ci
WORKDIR /src
COPY server/tsconfig.json ./server/
COPY server/src ./server/src
RUN npx --prefix server tsc -p shared/zdl/tsconfig.json \
 && npx --prefix server tsc -p shared/sync/tsconfig.json \
 && npx --prefix server tsc -p server/tsconfig.json \
 && npm prune --omit=dev --prefix server

FROM node:22-alpine
WORKDIR /app/server
ENV NODE_ENV=production
COPY --from=build /src/server/node_modules ./node_modules
COPY --from=build /src/server/dist ./dist
COPY --from=build /src/shared/zdl ./../shared/zdl
COPY --from=build /src/shared/sync ./../shared/sync
COPY server/package.json ./
COPY server/migrations ./migrations
COPY server/account-migrations ./account-migrations
COPY server/certs ./certs
USER node
EXPOSE 8787
CMD ["node", "dist/index.js"]
