// SPDX-FileCopyrightText: 2026 CrossWalk Data
// SPDX-License-Identifier: LicenseRef-CrossWalk-Proprietary
//
// package.json is the source of truth for the Tray version (CWDI-609). This checks every other place that carries it:
//   package-lock.json      "version" and packages[""].version
//   server/pom.xml         the project <version>: X.Y.Z or X.Y.Z-SNAPSHOT of the same X.Y.Z
// The OpenAPI document's info.version (api/openapi.yaml) is the version of the API contract, not of the Tray, and is not
// checked. Needs only Node; run it from the repository root: node scripts/check-version.mjs [root]
import { readFileSync } from 'node:fs';
import { join } from 'node:path';

const root = process.argv[2] ?? '.';
const SEMVER = /^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(-[0-9A-Za-z-]+(\.[0-9A-Za-z-]+)*)?$/;
const problems = [];
const read = (f) => readFileSync(join(root, f), 'utf8');

const version = JSON.parse(read('package.json')).version;
if (!SEMVER.test(version ?? '')) problems.push(`package.json: "${version}" is not a semantic version`);

const lock = JSON.parse(read('package-lock.json'));
if (lock.version !== version) problems.push(`package-lock.json: version is ${lock.version}, package.json has ${version}`);
if (lock.packages?.['']?.version !== version) problems.push(`package-lock.json: packages[""].version is ${lock.packages?.['']?.version}, package.json has ${version}`);

// the project's own <version> is the first one after the parent block
const pom = read('server/pom.xml');
const m = pom.match(/<\/parent>\s*<groupId>[^<]*<\/groupId>\s*<artifactId>[^<]*<\/artifactId>\s*<version>\s*([^<\s]+)\s*<\/version>/);
if (!m) problems.push('server/pom.xml: the project <version> was not found');
else {
  const base = m[1].replace(/-SNAPSHOT$/, '');
  if (base !== version) problems.push(`server/pom.xml: version is ${m[1]}, package.json has ${version} (X.Y.Z or X.Y.Z-SNAPSHOT expected)`);
}

if (problems.length) {
  console.error(problems.join('\n'));
  process.exit(1);
}
console.log(`Tray version ${version}: package.json, package-lock.json and server/pom.xml agree`);
