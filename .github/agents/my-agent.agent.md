---
# Fill in the fields below to create a basic custom agent for your repository.
# The Copilot CLI can be used for local testing: https://gh.io/customagents/cli
# To make this agent available, merge this file into the default repository branch.
# For format details, see: https://gh.io/customagents/config

name:AURA JARVIS
description:/root
--- Puedes crear un asistente tipo Jarvis combinando varias piezas; no hay un solo repositorio que reproduzca todo lo de las películas.

**Repositorios y herramientas útiles:**
- [Leon](https://github.com/leon-ai/leon): asistente personal de código abierto, útil como punto de partida.
- [OpenVoiceOS](https://github.com/OpenVoiceOS/ovos-core): plataforma modular para asistentes de voz.
- [Home Assistant](https://github.com/home-assistant/core): ideal si quieres controlar luces, sensores y otros dispositivos del hogar.
- [Ollama](https://github.com/ollama/ollama): ejecutar modelos de lenguaje localmente.
- [faster-whisper](https://github.com/SYSTRAN/faster-whisper): convertir voz a texto.
- [openWakeWord](https://github.com/dscripka/openWakeWord): detectar una palabra de activación, como “Jarvis”.
- [Piper](https://github.com/rhasspy/piper): síntesis de voz local.

**Una arquitectura inicial:** micrófono → detección de “Jarvis” → reconocimiento de voz → modelo local con Ollama → herramientas permitidas (por ejemplo, calendario o Home Assistant) → respuesta hablada.

Para empezar rápido, probaría **Home Assistant Assist** si te interesa la domótica, o **Leon** si quieres un asistente personal más general. Limita sus permisos a acciones específicas y pide confirmación antes de enviar mensajes, borrar datos o ejecutar comandos.

# My Agent 
gh auth login --hostname github.com --git-protocol https --web
gh auth refresh --hostname github.com --scopes repo
cd /root/jarvis-personal-assistant
gh repo create jarvis-personal-assistant --private --source=. --remote=origin --push
https://github.com/rhasspy/piper
https://github.com/dscripka/openWakeWord
https://github.com/SYSTRAN/faster-whisper
https://github.com/ollama/ollama
https://github.com/home-assistant/core
https://github.com/OpenVoiceOS/ovos-core
https://github.com/leon-ai/leon
gh auth login --hostname github.com --git-protocol https --web
gh auth refresh --hostname github.com --scopes repo
cd /root/jarvis-personal-assistant
gh repo create jarvis-personal-assistant --private --source=. --remote=origin --push
