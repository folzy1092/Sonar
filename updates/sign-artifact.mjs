import { createHash, createPrivateKey, createPublicKey, sign } from 'node:crypto';
import { createReadStream } from 'node:fs';

const [platform, id, timestamp, file] = process.argv.slice(2);
const tags = {
  windows: /^windows-v\d+\.\d+\.\d+[0-9A-Za-z.+-]{0,32}$/,
  macos: /^macos-v\d+\.\d+\.\d+\+[1-9]\d{0,8}$/,
  ios: /^ios-build-\d{1,9}$/,
  android: /^android-build-\d{1,9}$/,
};
const publishedAt = Number(timestamp);
if (!Object.hasOwn(tags, platform) || !tags[platform].test(id) || !file ||
    !Number.isSafeInteger(publishedAt) || publishedAt <= 0) {
  throw new Error('Expected platform, release tag, UTC Unix milliseconds and artifact path');
}

let key;
try {
  const der = Buffer.from(process.env.SONAR_UPDATE_CI_PRIVATE_KEY ?? '', 'base64');
  key = createPrivateKey({ key: der, format: 'der', type: 'pkcs8' });
} catch {
  throw new Error('SONAR_UPDATE_CI_PRIVATE_KEY must be a base64-encoded PKCS#8 Ed25519 key');
}
if (key.asymmetricKeyType !== 'ed25519') throw new Error('Expected an Ed25519 signing key');
const publicKey = createPublicKey(key).export({ format: 'jwk' });
const kid = createHash('sha256').update(Buffer.from(publicKey.x, 'base64url')).digest('base64url');
const hash = createHash('sha256');
let size = 0;
for await (const chunk of createReadStream(file)) {
  size += chunk.length;
  hash.update(chunk);
}
if (!size) throw new Error('Cannot sign an empty artifact');

const encode = (value) => Buffer.from(JSON.stringify(value)).toString('base64url');
const header = encode({ alg: 'EdDSA', kid, typ: 'sonar-artifact+jws' });
const payload = encode({ platform, id, published_at: publishedAt, size, sha256: hash.digest('hex') });
const input = `${header}.${payload}`;
process.stdout.write(`${input}.${sign(null, Buffer.from(input, 'ascii'), key).toString('base64url')}\n`);
