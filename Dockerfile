FROM ubuntu:latest
LABEL authors="Contributors"

ENTRYPOINT ["top", "-b"]