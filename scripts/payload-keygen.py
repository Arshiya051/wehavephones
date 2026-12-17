#!/usr/bin/env python3
"""Creates the signing key pair for payload.json (ECDSA P-256).

Public key  -> PayloadConfig.PUBLIC_KEY_B64 in the app.
Private key -> GitHub repository secret PAYLOAD_SIGNING_KEY (Settings > Secrets and variables > Actions).
Keep the private key out of the repository.
"""
import base64

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec

key = ec.generate_private_key(ec.SECP256R1())
private = key.private_bytes(serialization.Encoding.DER, serialization.PrivateFormat.PKCS8, serialization.NoEncryption())
public = key.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
print('PUBLIC KEY (put in PayloadConfig.java):\n' + base64.b64encode(public).decode() + '\n')
print('PRIVATE KEY (GitHub secret PAYLOAD_SIGNING_KEY, keep secret):\n' + base64.b64encode(private).decode())
