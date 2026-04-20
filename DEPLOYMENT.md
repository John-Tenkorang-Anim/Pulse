# Pulse Deployment Guide

Pulse has been fully containerized and uses multi-stage Docker builds to keep images small and secure. It automatically binds to dynamic environments.

You can easily deploy Pulse for free using **Render**.

## 1. Prerequisites
- Create a [Render.com](https://render.com) account.
- Push your local directory to a new public or private GitHub repository.

## 2. Deploy on Render
1. Go to your Render Dashboard and create a **New Web Service**.
2. Connect your GitHub repository.
3. In the Web Service settings, enter the following:
   - **Environment**: Docker
   - **Region**: (Choose your closest region)
   - **Branch**: `main`
   - **Build Command**: (Leave it blank, Docker will handle it)
4. Choose the **Free Instance Type**.

## 3. Configuration (Optional)
Render automatically provisions a `$PORT` environment variable which Pulse dynamically attaches to (modifying `config.txt` at startup). 

If you'd like to adjust default system tunings, you can set the following **Environment Variables** in Render:
- Any custom settings should be patched inside `config.txt` via your repository, or bound via environment substitutions in the `start.sh` Docker entrypoint if necessary in the future.

## 4. That's It!
Click **Deploy**. Render will automatically build the `eclipse-temurin:21` image and route external web and TCP traffic securely to your node. Your endpoints listed in `config.txt` will actively start being monitored.
