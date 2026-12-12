FROM eclipse-temurin:25.0.4.1_1-jdk-noble
RUN apt-get update && apt-get install -y --no-install-recommends \
      curl git iproute2 jq openssh-client procps python3 unzip \
    && rm -rf /var/lib/apt/lists/* \
    && install -d -o ubuntu -g ubuntu /work /home/ubuntu/.m2
USER ubuntu
ENV HOME=/home/ubuntu
WORKDIR /work
