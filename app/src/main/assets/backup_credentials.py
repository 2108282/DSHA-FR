"""Filter only DSH browser logins. BackupManager inlines this module in both Python assets."""
import os
import shutil
import stat
import subprocess
import tempfile

# Use DSH's own YAML 1.2 parser. Do not interpret string refs as YAML 1.1 booleans
# or dates. Only paths go in argv, and parser diagnostics may contain secrets.
_FILTER = r"""
const fs = require('node:fs')
const dsh = '/usr/local/lib/node_modules/@deepseek-ai/dsh'
const yaml = require(require.resolve('yaml', {paths: [dsh + '/node_modules/@deepseek-ai/dsh-credentials-local', dsh]}))

function remoteLogin(key) {
  return key === 'client-connection/browser-session' ||
    key === 'client-remote-connection/browser-session' ||
    /^(host-authentication-token|client-remote-connection)[/]device-credentials-[a-f0-9]{64}$/.test(key)
}

function read(path) {
  const text = path ? fs.readFileSync(path, 'utf8') : ''
  const doc = yaml.parseDocument(text, {intAsBigInt: true, prettyErrors: false})
  if (doc.errors.length || doc.warnings.length) throw Error()
  let data = doc.toJS({mapAsMap: true, maxAliasCount: 0}) ?? new Map()
  if (!(data instanceof Map)) throw Error()
  if (data.size && !data.has('version')) {
    // Legacy DSH stored a flat map of environment variable names to strings.
    for (const [k,v] of data) {
      if (typeof k !== 'string' || !/^[A-Za-z_][A-Za-z0-9_]*$/.test(k) || typeof v !== 'string') throw Error()
    }
    data = new Map([['version', 1n], ['refs', data]])
  }
  if (data.size && data.get('version') !== 1n) throw Error()
  const records = data.get('records') ?? new Map()
  if (!(records instanceof Map)) throw Error()
  for (const key of records.keys()) if (typeof key !== 'string') throw Error()
  return {data, records}
}

const {data, records} = read(process.argv[1])
for (const key of records.keys()) if (remoteLogin(key)) records.delete(key)
// Only the destination's own login records may survive a full restore.
if (process.argv[2]) {
  for (const [key, value] of read(process.argv[2]).records) {
    if (remoteLogin(key)) records.set(key, value)
  }
}
if (records.size) data.set('version', 1n).set('records', records)
if (data.size) process.stdout.write(yaml.stringify(data, {lineWidth: 0}))
"""


def stage_credentials(candidate, live, *, restoring):
    """Write only to the private candidate. Never edit the running DSH store."""
    def store(directory):
        path = os.path.join(directory, '.credentials.yaml')
        try:
            mode = os.lstat(path).st_mode
        except FileNotFoundError:
            return ''
        if not stat.S_ISREG(mode) or os.path.islink(directory):
            raise ValueError('凭据库必须是独立的普通文件')
        return path

    local = store(live)
    incoming = store(candidate) if restoring else local
    if not incoming and not local:
        return
    destination = os.path.join(candidate, '.credentials.yaml')
    fd, temp = tempfile.mkstemp(dir=candidate)
    try:
        with os.fdopen(fd, 'wb') as out:
            try:
                subprocess.run(['node', '-e', _FILTER, incoming, local if restoring else ''],
                               stdout=out, stderr=subprocess.DEVNULL, timeout=60, check=True)
            except (OSError, subprocess.SubprocessError):
                if restoring:
                    raise ValueError('无法过滤旧包的远程登录记录，已保留本机数据') from None
                # 备份优先保全其他账号配置。丢弃解析器的部分输出，原样复制并通知调用方。
                out.seek(0)
                out.truncate()
                with open(incoming, 'rb') as source:
                    shutil.copyfileobj(source, out)
                status = 'unfiltered'
            else:
                status = 'filtered'
        if incoming or os.path.getsize(temp):
            os.replace(temp, destination)
        return status
    finally:
        if os.path.exists(temp):
            os.unlink(temp)
