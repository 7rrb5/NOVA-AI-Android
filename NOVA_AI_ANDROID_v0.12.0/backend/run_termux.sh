#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
if ! command -v python >/dev/null 2>&1; then
  pkg install -y python
fi
python -m pip install --upgrade pip
python -m pip install -r requirements.txt
if [ ! -f .env ]; then
  cp .env.example .env
  echo "Created backend/.env. Edit it and fill NOVA_API_TOKEN, MODEL_API_KEY, MODEL_NAME and MEMORY_ENCRYPTION_KEY."
  echo "Generate the memory key with: python -c 'from cryptography.fernet import Fernet; print(Fernet.generate_key().decode())'"
  echo "Then run this script again."
  exit 0
fi
exec python -m uvicorn nova.main:app --host 127.0.0.1 --port 8000
