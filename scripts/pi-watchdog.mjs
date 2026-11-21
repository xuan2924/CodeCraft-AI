import { execFileSync } from "node:child_process";
import { setTimeout as sleep } from "node:timers/promises";
import { pathToFileURL } from "node:url";

export const message =
    "定时恢复提醒：如果此前因网络或请求错误中断，且用户已授权的任务尚未完成，continue";

export function tick(target, run) {
    const response = run(["agent", "get", target]);
    const agent = response.result?.agent;
    if (!agent || agent.agent !== "pi")
        throw new Error("目标不存在或不是 Pi，停止提醒。");
    if (!["idle", "done"].includes(agent.agent_status))
        return `跳过：${agent.agent_status}`;
    // Never retry a failed submission: it may already have reached the terminal.
    run(["agent", "prompt", target, message]);
    return "已发送恢复提醒";
}

async function main() {
    const [target, seconds = "300", ...extra] = process.argv.slice(2);
    if (!target || target === "--help") {
        console.log(
            "用法：node scripts/pi-watchdog.mjs <Pi 名称或 pane ID> [间隔秒数，默认 300]\n在另一个 Herdr 终端运行；Ctrl+C 停止。首次提醒在一个间隔后。",
        );
        if (!target) process.exitCode = 1;
        return;
    }
    const interval = Number(seconds);
    if (
        extra.length ||
        !Number.isFinite(interval) ||
        interval < 10 ||
        interval > 86400
    ) {
        throw new Error("间隔必须为 10–86400 秒。");
    }
    if (process.env.HERDR_ENV !== "1")
        throw new Error("请在 Herdr 管理的终端内运行。");
    const run = (args) =>
        JSON.parse(
            execFileSync("herdr", args, {
                encoding: "utf8",
                timeout: 15000,
                windowsHide: true,
                stdio: ["ignore", "pipe", "pipe"],
            }),
        );
    console.log(
        `目标 ${target}，每 ${interval} 秒检查；Ctrl+C 停止。发送失败将退出，避免重复提交。`,
    );
    while (true) {
        await sleep(interval * 1000);
        console.log(`${new Date().toISOString()} ${tick(target, run)}`);
    }
}

if (
    process.argv[1] &&
    import.meta.url === pathToFileURL(process.argv[1]).href
) {
    main().catch((error) => {
        console.error(`提醒已停止：${error.message}`);
        process.exitCode = 1;
    });
}
