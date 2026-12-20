let nexoKey = null
const nexoMarker = Buffer.from("NEXO-MAGPIE-AEAD-1\n")

function nexoOpen(encoded) {
  if (!encoded.subarray(0, nexoMarker.length).equals(nexoMarker) || encoded.length < nexoMarker.length + 28) {
    throw new Error("invalid encrypted credential file")
  }
  const nonce = encoded.subarray(nexoMarker.length, nexoMarker.length + 12)
  const body = encoded.subarray(nexoMarker.length + 12)
  const decipher = createDecipheriv("aes-256-gcm", nexoKey, nonce)
  decipher.setAuthTag(body.subarray(body.length - 16))
  return Buffer.concat([decipher.update(body.subarray(0, body.length - 16)), decipher.final()])
}

function nexoSeal(plaintext) {
  const nonce = randomBytes(12)
  const cipher = createCipheriv("aes-256-gcm", nexoKey, nonce)
  const body = Buffer.concat([cipher.update(plaintext), cipher.final()])
  return Buffer.concat([nexoMarker, nonce, body, cipher.getAuthTag()])
}

function nexoRead(p) {
  const data = fs.readFileSync(p)
  return nexoKey ? nexoOpen(data) : data
}
