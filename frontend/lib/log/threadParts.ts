export const MAX_CONTINUATIONS = 20;
export const MAX_LOG_TEXT = 50000;

export function submittedParts(parts: string[]) {
  const last = parts.findLastIndex((part) => !!part.trim());
  const content = parts.slice(0, last + 1);
  return content.some((part) => !part.trim()) ? null : content;
}

export function nextPartDisabled(parts: string[], firstReady: boolean) {
  if (parts.length >= MAX_CONTINUATIONS) return "한 번에 최대 20개까지 이어 쓸 수 있습니다.";
  if (!firstReady) return "첫 글 또는 사진을 추가해주세요.";
  if (parts.at(-1)?.trim() === "") return "마지막 글을 먼저 작성해주세요.";
  return "";
}
