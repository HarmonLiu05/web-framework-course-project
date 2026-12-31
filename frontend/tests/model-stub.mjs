import { createServer } from "node:http";

createServer(async (request, response) => {
  if (request.url !== "/v1/chat/completions") return response.end("ready");
  let body = "";
  request.setEncoding("utf8");
  for await (const chunk of request) body += chunk;
  const { messages } = JSON.parse(body);
  const prompt = messages.at(-1).content;
  response.writeHead(200, { "Content-Type": "text/event-stream" });
  const delta = content => response.write("data: " + JSON.stringify({ choices: [{ delta: { content } }] }) + "\n\n");
  delta("**第一段**");
  if (prompt === "等待停止") {
    const timer = setInterval(() => delta("…"), 500);
    response.on("close", () => clearInterval(timer));
    return;
  }
  delta("\n\n收到 " + messages.length + " 条消息 <img src=x>");
  response.end("data: [DONE]\n\n");
}).listen(18083, "127.0.0.1");
