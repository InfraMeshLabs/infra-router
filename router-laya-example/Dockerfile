# Base image pinned by the multi-arch index digest (linux/amd64 and linux/arm64 both resolve from it).
# To update: docker buildx imagetools inspect python:3.12-slim, copy the top-level "Digest" (the index,
# not a per-platform manifest), replace it here and rebuild.
FROM python:3.12-slim@sha256:5b5fe805d367f8f5a359ded6ab2652b7f9a206453ee6ee789c0045ba6ec15016

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    PIP_NO_CACHE_DIR=1

RUN useradd --create-home app
WORKDIR /home/app/router

# requirements.txt pins every package by version + SHA-256 (generated from requirements.in, see README).
# --require-hashes refuses any artifact that is not in it; --only-binary never builds an sdist here.
# torch is the CPU-only wheel from download.pytorch.org (a pinned URL in the lock), so no CUDA packages.
COPY requirements.txt .
RUN pip install --require-hashes --only-binary :all: -r requirements.txt

COPY application.yml .
COPY app ./app

# The Laya checkpoint (~846MB) is NOT baked into the image: it is downloaded on first
# start, into this user's cache directory. Mount a volume there to keep it across runs.
# LAYA_REVISION=reviewed pins it to the commit laya 0.4.13 ships as reviewed (PINNED_REVISIONS), and
# LAYA_SHA256_DIGESTS makes laya check the weights against Hugging Face's published LFS SHA-256 for that
# commit before loading them; a mismatch fails startup. See README, "Checkpoint integrity".
ENV LAYA_REVISION=reviewed \
    LAYA_SHA256_DIGESTS='{"english":{"model.safetensors":"891102d372688fc2a094dac56a384bc537b87c63f21f9f3dac0be2b7cbc8d86c"},"multilingual":{"model.safetensors":"9d628fd971b700382ac6f65920a86f149777b2e748e0c955fb3b19695aa8f204","tokenizer/tokenizer.json":"609d8f4c067cd3950f88594c5a802616cea245823836ef5848ee4fc40aab5b6f"}}'
USER app

EXPOSE 8093

CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8093"]
