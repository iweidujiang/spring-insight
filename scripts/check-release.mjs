#!/usr/bin/env node
/**
 * 发版前核对对外版本是否一致：徽章、Compose 镜像标签、更新说明。
 * 开发线上对外文档仍写已发版本；去掉 SNAPSHOT 准备打标签时，对外版本必须改成即将发布的号，且 Unreleased 已挪走。
 *
 * 用法（仓库根目录）：
 *   node scripts/check-release.mjs
 */

import { readFileSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const repoRoot = resolve(dirname(fileURLToPath(import.meta.url)), '..')

const problems = []

/**
 * @param {string} message
 */
function fail(message) {
  problems.push(message)
}

/**
 * @param {string} relative
 * @returns {string}
 */
function read(relative) {
  return readFileSync(resolve(repoRoot, relative), 'utf8')
}

/**
 * @param {string} xml
 * @param {string} tag
 * @returns {string}
 */
function property(xml, tag) {
  const matched = xml.match(new RegExp(`<${tag}>([^<]+)</${tag}>`))
  return matched ? matched[1].trim() : ''
}

/**
 * 根 POM 的自身版本（artifactId 之后的第一个 version）。
 *
 * @param {string} xml
 * @returns {string}
 */
function rootVersion(xml) {
  const matched = xml.match(/<artifactId>\s*spring-insight-parent\s*<\/artifactId>[\s\S]*?<version>([^<]+)<\/version>/)
  return matched ? matched[1].trim() : ''
}

/**
 * 子模块 parent 版本。
 *
 * @param {string} xml
 * @returns {string}
 */
function parentVersion(xml) {
  const matched = xml.match(/<parent>[\s\S]*?<version>([^<]+)<\/version>[\s\S]*?<\/parent>/)
  return matched ? matched[1].trim() : ''
}

/**
 * 子模块自己的版本；没有则空串（Server 继承父版本）。
 *
 * @param {string} xml
 * @returns {string}
 */
function ownVersion(xml) {
  const parentEnd = xml.indexOf('</parent>')
  const rest = parentEnd >= 0 ? xml.slice(parentEnd) : xml
  const stop = rest.search(/<(properties|dependencies|build|dependencyManagement)>/)
  const head = stop >= 0 ? rest.slice(0, stop) : rest
  const matched = head.match(/<version>([^<]+)<\/version>/)
  return matched ? matched[1].trim() : ''
}

/**
 * @param {string} changelog
 * @param {string} heading
 * @param {string | null} until
 * @returns {string}
 */
function sliceHeading(changelog, heading, until) {
  const start = changelog.indexOf(heading)
  if (start < 0) return ''
  const from = start + heading.length
  const end = until ? changelog.indexOf(until, from) : -1
  return changelog.slice(start, end < 0 ? changelog.length : end)
}

/**
 * @param {string} section
 * @returns {string}
 */
function firstReleased(section) {
  const matched = section.match(/^## \[(\d+\.\d+\.\d+)\]/m)
  return matched ? matched[1] : ''
}

/**
 * @param {string} section
 * @returns {string | null} null 表示没有 Unreleased 标题
 */
function unreleasedBody(section) {
  const matched = section.match(/## \[Unreleased\]([\s\S]*?)(?=\n## \[)/)
  return matched ? matched[1] : null
}

/**
 * @param {string} body
 * @returns {number}
 */
function bulletCount(body) {
  return (body.match(/^\s*[-*] /gm) || []).length
}

/**
 * @param {boolean} snapshot
 * @param {string} label
 * @param {string} pomVersion
 * @param {string} published
 * @param {string | null} unreleased
 */
function checkLine(snapshot, label, pomVersion, published, unreleased) {
  if (!published) {
    fail(`${label} 的更新说明里找不到已发布版本`)
    return
  }
  if (unreleased == null) {
    fail(`${label} 的更新说明缺少 Unreleased，下一版没有地方写`)
  }
  if (snapshot) {
    if (published === pomVersion) {
      fail(`${label} 还是 ${pomVersion}，对外文档不应写成开发版本`)
    }
    return
  }
  if (published !== pomVersion) {
    fail(`${label} 准备发布 ${pomVersion}，但对外文档仍是 ${published}`)
  }
  const bullets = unreleased == null ? 0 : bulletCount(unreleased)
  if (bullets > 0) {
    fail(`${label} 准备发布 ${pomVersion}，Unreleased 里还有 ${bullets} 条没挪进版本说明`)
  }
}

const rootPom = read('pom.xml')
const parent = rootVersion(rootPom)
const serverVersion = property(rootPom, 'server.version')
const agentVersion = property(rootPom, 'agent.version')

if (!parent || !serverVersion || !agentVersion) {
  fail('根 POM 缺少父版本、server.version 或 agent.version')
}
if (parent !== serverVersion) {
  fail(`父 POM 版本是 ${parent || '空'}，server.version 是 ${serverVersion || '空'}，两者要相同`)
}

const serverPom = read('insight-server/pom.xml')
const agentPom = read('insight-agent/pom.xml')
const starterPom = read('spring-insight-agent-starter/pom.xml')

if (parentVersion(serverPom) !== parent) {
  fail(`insight-server 的父版本不是 ${parent}`)
}
const serverOwn = ownVersion(serverPom)
if (serverOwn && serverOwn !== parent) {
  fail(`insight-server 的版本是 ${serverOwn}，应继承父 POM ${parent}`)
}
for (const [name, xml] of [
  ['insight-agent', agentPom],
  ['spring-insight-agent-starter', starterPom]
]) {
  if (parentVersion(xml) !== parent) {
    fail(`${name} 的父版本不是 ${parent}`)
  }
  if (ownVersion(xml) !== agentVersion) {
    fail(`${name} 的版本是 ${ownVersion(xml) || '空'}，agent.version 是 ${agentVersion}`)
  }
}

const changelog = read('CHANGELOG.md')
const serverSection = sliceHeading(changelog, '\n# Server', '\n# Agent')
const agentSection = sliceHeading(changelog, '\n# Agent', null)
const publishedServer = firstReleased(serverSection)
const publishedAgent = firstReleased(agentSection)
const serverUnreleased = unreleasedBody(serverSection)
const agentUnreleased = unreleasedBody(agentSection)

checkLine(serverVersion.endsWith('-SNAPSHOT'), '监测中心', serverVersion, publishedServer, serverUnreleased)
checkLine(agentVersion.endsWith('-SNAPSHOT'), 'Agent', agentVersion, publishedAgent, agentUnreleased)

const readme = read('README.md')
const compose = read('compose.yaml')
const envExample = read('.env.example')
const appYml = read('insight-server/src/main/resources/application.yml')

/**
 * @param {string} label
 * @param {string} actual
 * @param {string} expected
 */
function expectVersion(label, actual, expected) {
  if (actual !== expected) {
    fail(`${label} 是 ${actual || '空'}，应与已发版本 ${expected} 一致`)
  }
}

const serverBadge = (readme.match(/badge\/Server-([0-9.]+)-/) || [])[1] || ''
const agentBadge = (readme.match(/badge\/Agent-([0-9.]+)-/) || [])[1] || ''
expectVersion('README 监测中心徽章', serverBadge, publishedServer)
expectVersion('README Agent 徽章', agentBadge, publishedAgent)

const composeTag = (compose.match(/ghcr\.io\/iweidujiang\/spring-insight-server:([0-9.]+)/) || [])[1] || ''
expectVersion('Compose 默认镜像', composeTag, publishedServer)

const readmeImages = [...readme.matchAll(/ghcr\.io\/iweidujiang\/spring-insight-server:([0-9.]+)/g)].map((m) => m[1])
if (readmeImages.length === 0 || readmeImages.some((tag) => tag !== publishedServer)) {
  fail(`README 里的镜像标签是 ${readmeImages.join('、') || '空'}，应都是 ${publishedServer}`)
}

const jars = [...readme.matchAll(/insight-server-([0-9.]+)\.jar/g)].map((m) => m[1])
if (jars.length === 0 || jars.some((tag) => tag !== publishedServer)) {
  fail(`README 里的 jar 名是 ${jars.join('、') || '空'}，应都是 insight-server-${publishedServer}.jar`)
}

const starterSample = (readme.match(/spring-insight-agent-starter[\s\S]*?<version>([^<]+)<\/version>/) || [])[1] || ''
expectVersion('README 接入示例里的 Starter', starterSample.trim(), publishedAgent)

const serverTable = (readme.match(/`insight-server` \|[^|]*\| `([0-9.]+)`/) || [])[1] || ''
const starterTable = (readme.match(/`spring-insight-agent-starter` \|[^|]*\| `([0-9.]+)`/) || [])[1] || ''
expectVersion('README 版本表里的监测中心', serverTable, publishedServer)
expectVersion('README 版本表里的 Starter', starterTable, publishedAgent)

if (!appYml.includes('@server.version@') || !appYml.includes('@agent.version@')) {
  fail('关于页版本应继续用打包时的 server.version / agent.version，不要在配置里写死')
}

const envTag = (envExample.match(/ghcr\.io\/iweidujiang\/spring-insight-server:([0-9.]+)/) || [])[1] || ''
if (envTag) expectVersion('.env.example 里的镜像示例', envTag, publishedServer)

const serverRelease = serverSection.slice(serverSection.indexOf(`## [${publishedServer}]`))
const serverReleaseBody = serverRelease.split(/\n## \[/)[0]
const changelogImage = (serverReleaseBody.match(/spring-insight-server:([0-9.]+)/) || [])[1] || ''
const changelogJar = (serverReleaseBody.match(/insight-server-([0-9.]+)\.jar/) || [])[1] || ''
expectVersion('更新说明里这一版的镜像', changelogImage, publishedServer)
expectVersion('更新说明里这一版的 jar', changelogJar, publishedServer)

const agentRelease = agentSection.slice(agentSection.indexOf(`## [${publishedAgent}]`))
const agentReleaseBody = agentRelease.split(/\n## \[/)[0]
if (!agentReleaseBody.includes(`:${publishedAgent}`)) {
  fail(`更新说明里 Agent ${publishedAgent} 的坐标没有写这个版本`)
}

if (problems.length) {
  console.error('发版核对没通过：')
  for (const problem of problems) console.error(`- ${problem}`)
  process.exit(1)
}

const serverNotes = serverUnreleased == null ? '缺少 Unreleased' : `${bulletCount(serverUnreleased)} 条未发布说明`
const agentNotes = agentUnreleased == null ? '缺少 Unreleased' : `${bulletCount(agentUnreleased)} 条未发布说明`
console.log(`已发监测中心 ${publishedServer}，Agent ${publishedAgent}`)
console.log(`开发线监测中心 ${serverVersion}，Agent ${agentVersion}`)
console.log(`更新说明：监测中心 ${serverNotes}，Agent ${agentNotes}`)
console.log('徽章、镜像标签和已发版本一致')
