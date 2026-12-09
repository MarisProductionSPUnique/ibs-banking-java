FROM nginx:alpine
RUN apk add --no-cache python3
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY live_log_feed.py /opt/ibs/live_log_feed.py
COPY --chmod=755 start-live-log-feed.sh /docker-entrypoint.d/45-live-log-feed.sh
EXPOSE 8080
