// A UTF-8 character, CRLF or event may span multiple network chunks.
export async function readChatStream(response, receive) {
  const reader = response.body.pipeThrough(new TextDecoderStream()).getReader();
  let pending = "";
  try {
    while (true) {
      const { value, done } = await reader.read();
      if (done) throw new Error("连接中断，请查看已保存的回答。");
      const frames = (pending + value).split(/\r?\n\r?\n/);
      pending = frames.pop();
      for (const frame of frames) {
        const lines = frame.split(/\r?\n/);
        const event = lines.find(line => line.startsWith("event:"))?.slice(6).trim();
        if (!event) continue;
        const data = lines.filter(line => line.startsWith("data:")).map(line => line.slice(5)).join("\n");
        receive(event, JSON.parse(data));
        if (event === "done" || event === "error") return;
      }
    }
  } finally {
    await reader.cancel().catch(() => {});
  }
}
