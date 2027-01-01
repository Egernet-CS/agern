// Puts what the Gradle build needs into DIR, and runs nothing of it: Gradle itself (gradle.zip, checksum in
// gradle-wrapper.properties) and every file of gradle/verification-metadata.xml (maven/, a Maven repository). A file is
// used only when its SHA-256 is the one listed, so it does not matter which server it came from, or that it was
// downloaded by an earlier run: files are kept in CACHE by their checksum, and checked again when they are read.
//
//   node scripts/control-build/fetch.mjs DIR CACHE        (in the root of the sources)
import { createHash } from 'node:crypto';
import { mkdir, readFile, rename, writeFile } from 'node:fs/promises';
import { dirname, join } from 'node:path';

const REPOSITORIES = ['https://repo.maven.apache.org/maven2', 'https://plugins.gradle.org/m2'];
// Only the tests use these (PostgreSQL for every platform, large); a build that needed one would fail without it.
const SKIPPED = new Set(['io.zonky.test', 'io.zonky.test.postgres']);
const PARALLEL = 12;
const ATTEMPTS = 4;

const [dir, cache] = process.argv.slice(2);
if (!dir || !cache) throw new Error('usage: fetch.mjs DIR CACHE');

const sleep = (ms) => new Promise((done) => setTimeout(done, ms));
const sha256 = (data) => createHash('sha256').update(data).digest('hex');

/** What the first of [urls] with the right content has, or the cache: [sums] are the accepted checksums. */
async function download(urls, sums) {
  for (const sum of sums) {
    const data = await readFile(join(cache, sum)).catch(() => null);
    if (data && sha256(data) === sum) return data;
  }
  let why = '';
  for (let attempt = 1; attempt <= ATTEMPTS; attempt++) {
    for (const url of urls) {
      try {
        const r = await fetch(url);
        if (!r.ok) {
          await r.body?.cancel();
          why = `${url}: HTTP ${r.status}`;
          continue;
        }
        const data = Buffer.from(await r.arrayBuffer());
        const sum = sha256(data);
        if (sums.includes(sum)) {
          await writeFile(join(cache, `${sum}.part`), data);
          await rename(join(cache, `${sum}.part`), join(cache, sum));
          return data;
        }
        why = `${url}: SHA-256 is ${sum}, expected ${sums.join(' or ')}`;
      } catch (e) {
        why = `${url}: ${e.cause?.message ?? e.message}`;
      }
    }
    if (attempt < ATTEMPTS) await sleep(attempt * 2000);
  }
  throw new Error(why);
}

await mkdir(cache, { recursive: true });

async function save(path, data) {
  await mkdir(dirname(path), { recursive: true });
  await writeFile(path, data);
}

const wrapper = Object.fromEntries(
  (await readFile('gradle/wrapper/gradle-wrapper.properties', 'utf8')).split('\n').filter((l) => /^\w+=/.test(l)).map((l) => {
    const i = l.indexOf('=');
    return [l.slice(0, i), l.slice(i + 1).trim().replaceAll('\\:', ':')];
  }),
);
if (!/^https:\/\/services\.gradle\.org\/distributions\/gradle-[\w.-]+\.zip$/.test(wrapper.distributionUrl ?? '')) throw new Error('unexpected distributionUrl');
if (!/^[0-9a-f]{64}$/.test(wrapper.distributionSha256Sum ?? '')) throw new Error('no distributionSha256Sum');

// The file is written by Gradle, one element per line, attributes in a fixed order; anything else in <components> is an error.
const components = [];
let component = null;
let artifact = null;
const xml = await readFile('gradle/verification-metadata.xml', 'utf8');
const body = xml.slice(xml.indexOf('<components>') + '<components>'.length, xml.indexOf('</components>'));
for (const line of body.split('\n').map((l) => l.trim()).filter(Boolean)) {
  let m;
  if ((m = /^<component group="([\w.-]+)" name="([\w.-]+)" version="([\w.-]+)">$/.exec(line)))
    components.push((component = { group: m[1], base: [...m[1].split('.'), m[2], m[3]].join('/'), files: [] }));
  else if ((m = /^<artifact name="([\w.+-]+)">$/.exec(line))) artifact = { name: m[1], sums: [] };
  else if ((m = /^<(?:sha256|also-trust) value="([0-9a-f]{64})"(?: origin="[^"]*")?(?: reason="[^"]*")?\/?>$/.exec(line))) artifact.sums.push(m[1]);
  else if (line === '</artifact>') component.files.push(artifact);
  else if (!['</component>', '</sha256>'].includes(line)) throw new Error(`verification-metadata.xml: unexpected line: ${line}`);
}
const wanted = components.filter((c) => !SKIPPED.has(c.group));
if (wanted.length === 0) throw new Error('verification-metadata.xml lists nothing');

let count = 0;
async function fetchFile(base, name, sums) {
  const data = await download(REPOSITORIES.map((r) => `${r}/${base}/${name}`), sums);
  await save(join(dir, 'maven', base, name), data);
  count++;
  return data;
}
/** A component's files; its .module file comes first: it can give a file another name on the server than in the list. */
async function fetchComponent({ base, files }) {
  const urls = new Map();
  for (const f of files.filter((x) => x.name.endsWith('.module'))) {
    const module = JSON.parse(await fetchFile(base, f.name, f.sums));
    for (const x of (module.variants ?? []).flatMap((v) => v.files ?? [])) if (/^[\w.+-]+$/.test(x.url)) urls.set(x.name, x.url);
  }
  for (const f of files.filter((x) => !x.name.endsWith('.module'))) await fetchFile(base, urls.get(f.name) ?? f.name, f.sums);
}

const failed = [];
const queue = wanted.map((c) => () => fetchComponent(c));
queue.unshift(async () => save(join(dir, 'gradle.zip'), await download([wrapper.distributionUrl], [wrapper.distributionSha256Sum])));
await Promise.all(
  Array.from({ length: PARALLEL }, async () => {
    for (let job; (job = queue.shift()); ) await job().catch((e) => failed.push(e.message));
  }),
);
if (failed.length > 0) {
  console.error(failed.join('\n'));
  process.exit(1);
}
console.log(`${count} files and Gradle`);
