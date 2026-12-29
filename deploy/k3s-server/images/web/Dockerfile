# The site image: nginx with our page and config inside. Built and pushed by .github/workflows/web-image.yml.
FROM nginx:1.30.8-alpine
COPY nginx/default.conf /etc/nginx/conf.d/default.conf
COPY html/index.html /usr/share/nginx/html/index.html
