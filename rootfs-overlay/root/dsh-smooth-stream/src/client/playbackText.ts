/** Final snapshots may remove LF or CRLF suffixes without replacing body text. */
export function isFinalNewlineTrim(previousText: string, nextText: string): boolean {
  return previousText.startsWith(nextText) && /^(?:\r?\n)+$/.test(previousText.slice(nextText.length))
}
