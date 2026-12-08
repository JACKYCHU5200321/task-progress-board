/**
 * ActiDuo 云端接力与每日早报 Worker（部署在免费的 Cloudflare Workers 上，零本地占用）
 *
 * 路由说明：
 * - POST /          : 远期任务提醒接力（>7天提醒自动续力 + Upstash Redis 版本号校验）
 * - POST /briefing  : 每日 AI 早报定时触发（从 Redis 读取最新任务快照 -> 调用 AI 生成早报 -> 推送到微信）
 *
 * 环境变量（在 Cloudflare Worker -> Settings -> Variables and Secrets 中配置）：
 * - QSTASH_URL              = https://qstash-eu-central-1.upstash.io
 * - QSTASH_TOKEN            = 你的 QSTASH_TOKEN
 * - UPSTASH_REDIS_REST_URL  = 你的 Upstash Redis REST URL
 * - UPSTASH_REDIS_REST_TOKEN= 你的 Upstash Redis REST Token
 * - AI_API_KEY              = 你的硅基流动 API Key（用于云端生成每日早报）
 * - AI_BASE_URL             = https://api.siliconflow.cn/v1/chat/completions
 * - AI_MODEL                = Qwen/Qwen3.8-27B
 */
export default {
  async fetch(request, env) {
    const url = new URL(request.url);

    // 每日 AI 早报定时触发入口
    if (url.pathname === '/briefing' && request.method === 'POST') {
      return handleDailyBriefing(request, env);
    }

    if (request.method !== 'POST') {
      return new Response('ActiDuo Relay & Briefing Worker is running.', { status: 200 });
    }

    const body = await request.json();
    const { taskId, version, targetEpoch, targetUrl, payload } = body;

    // 0. 核对 Upstash Redis 中的任务提醒版本号（若已配置 Redis）
    if (env.UPSTASH_REDIS_REST_URL && env.UPSTASH_REDIS_REST_TOKEN && taskId && version) {
      const redisBase = env.UPSTASH_REDIS_REST_URL.replace(/\/$/, '');
      const checkRes = await fetch(`${redisBase}/get/actiduo:remind:${taskId}`, {
        headers: { Authorization: `Bearer ${env.UPSTASH_REDIS_REST_TOKEN}` },
      });
      if (checkRes.ok) {
        const checkData = await checkRes.json();
        if (checkData.result !== version) {
          return new Response('Task reminder cancelled or superseded.', { status: 200 });
        }
      }
    }

    const nowSec = Math.floor(Date.now() / 1000);
    const remaining = targetEpoch - nowSec;

    // 1. 已经到点（允许 30 秒误差）：确认有效后直接向微信推送目标发送
    if (remaining <= 30) {
      const directRes = await fetch(targetUrl, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      });
      if (env.UPSTASH_REDIS_REST_URL && env.UPSTASH_REDIS_REST_TOKEN && taskId) {
        const redisBase = env.UPSTASH_REDIS_REST_URL.replace(/\/$/, '');
        await fetch(`${redisBase}/del/actiduo:remind:${taskId}`, {
          method: 'POST',
          headers: { Authorization: `Bearer ${env.UPSTASH_REDIS_REST_TOKEN}` },
        });
      }
      return new Response(await directRes.text(), { status: directRes.status });
    }

    const qstashBase = (env.QSTASH_URL || 'https://qstash.upstash.io').replace(/\/$/, '');
    const maxWindow = 6 * 24 * 3600 + 18 * 3600; // 6天18小时

    // 2. 预约下一次唤醒本 Worker（若已进入 7 天窗口则直达 targetEpoch，否则 6 天后再接力）
    const nextHopEpoch = remaining <= maxWindow ? targetEpoch : nowSec + 6 * 24 * 3600;
    const relayRes = await fetch(`${qstashBase}/v2/publish/${request.url}`, {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${env.QSTASH_TOKEN}`,
        'Content-Type': 'application/json',
        'Upstash-Forward-Content-Type': 'application/json',
        'Upstash-Not-Before': String(nextHopEpoch),
      },
      body: JSON.stringify(body),
    });
    return new Response(await relayRes.text(), { status: relayRes.status });
  },
};

/**
 * 处理每日 AI 早报：读取 Redis 快照 -> 调用 AI 总结 -> 推送至微信
 */
async function handleDailyBriefing(request, env) {
  let reqBody = {};
  try {
    reqBody = await request.json();
  } catch {
    reqBody = {};
  }

  let tasks = [];
  if (env.UPSTASH_REDIS_REST_URL && env.UPSTASH_REDIS_REST_TOKEN) {
    const redisBase = env.UPSTASH_REDIS_REST_URL.replace(/\/$/, '');
    const snapRes = await fetch(`${redisBase}/get/actiduo:briefing:snapshot`, {
      headers: { Authorization: `Bearer ${env.UPSTASH_REDIS_REST_TOKEN}` },
    });
    if (snapRes.ok) {
      const snapData = await snapRes.json();
      if (snapData.result) {
        const parsed = JSON.parse(snapData.result);
        tasks = Array.isArray(parsed.tasks) ? parsed.tasks : [];
      }
    }
  }

  const shanghaiNow = new Date(Date.now() + 8 * 3600 * 1000).toISOString().slice(0, 16).replace('T', ' ');
  let briefingText = '☀️ 早安！今天暂无待办任务，祝你拥有轻松高效的一天！';

  if (tasks.length > 0) {
    const sortedTasks = [...tasks].sort((a, b) => (a.dueDate || '9999').localeCompare(b.dueDate || '9999'));
    const grouped = new Map();
    for (const t of sortedTasks) {
      const proj = t.project || '未分类';
      if (!grouped.has(proj)) grouped.set(proj, []);
      const due = t.dueDate ? t.dueDate.replace('T', ' ') : '无截止';
      grouped.get(proj).push(`• ${t.title} (${due})`);
    }
    const groupedText = Array.from(grouped.entries())
      .map(([proj, items]) => `【${proj}】\n${items.join('\n')}`)
      .join('\n\n');

    const firstTask = sortedTasks[0];
    const fallbackTip = firstTask
      ? `💡 今日小建议：目前最临近的是「${firstTask.title}」，记得提前安排时间准备哦！`
      : '💡 今日小建议：保持节奏，逐项推进就好！';
    const fallbackMsg = `☀️ 早安！今天共有 ${tasks.length} 项待办等着你，一起元气满满地开始吧：\n\n${groupedText}\n\n${fallbackTip}`;

    if (env.AI_API_KEY) {
      try {
        const aiUrl = env.AI_BASE_URL || 'https://api.siliconflow.cn/v1/chat/completions';
        const aiRes = await fetch(aiUrl, {
          method: 'POST',
          headers: {
            Authorization: `Bearer ${env.AI_API_KEY}`,
            'Content-Type': 'application/json',
          },
          body: JSON.stringify({
            model: env.AI_MODEL || 'Qwen/Qwen3.8-27B',
            temperature: 0.4,
            messages: [
              {
                role: 'system',
                content: `你是 ActiDuo 贴心效率助手。现在北京时间是 ${shanghaiNow}。请根据已按项目分组的任务，写一份有温度、适合手机微信窄屏阅读的「每日早安行动简报」，包含三部分：1. 开头一句温暖自然的早安问候；2. 按【项目名】分组列出任务（• 开头，附带年份的完整截止日期时间如 2026-12-02 09:00，不要重复项目名，不要写提醒时间）；3. 结尾给出一句具体的「💡 今日小建议」。纯文本排版（不要用**或#），220字以内。`,
              },
              { role: 'user', content: groupedText },
            ],
          }),
        });
        if (aiRes.ok) {
          const aiJson = await aiRes.json();
          const rawGenerated = aiJson?.choices?.[0]?.message?.content || '';
          const generated = rawGenerated.replace(/<think>[\s\S]*?<\/think>\s*/g, '').trim();
          briefingText = generated || fallbackMsg;
        } else {
          briefingText = fallbackMsg;
        }
      } catch {
        briefingText = fallbackMsg;
      }
    } else {
      briefingText = fallbackMsg;
    }
  }

  const targetUrl = reqBody.targetUrl || 'https://www.pushplus.plus/send';
  const wechatProvider = reqBody.wechatProvider || 'pushplus';
  const wechatChannel = reqBody.wechatChannel || 'clawbot';
  const wechatToken = reqBody.wechatToken || env.WECHAT_TOKEN || '';

  if (!wechatToken) {
    return new Response('Missing wechatToken', { status: 400 });
  }

  const pushPayload =
    wechatProvider === 'serverchan'
      ? { title: '☀️ ActiDuo 今日早安简报', desp: briefingText }
      : {
          token: wechatToken,
          title: '☀️ ActiDuo 今日早安简报',
          content: wechatChannel === 'wechat' ? briefingText.replace(/\n/g, '<br/>') : briefingText,
          channel: wechatChannel,
          template: wechatChannel === 'wechat' ? 'html' : 'txt',
        };

  let pushRes = await fetch(targetUrl, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(pushPayload),
  });
  let pushText = await pushRes.text();

  // 若恰好与同秒其他推送撞车触发频控（429 或 PushPlus 999），等待 5 秒后自动重试一次
  if (pushRes.status === 429 || pushText.includes('"code":999')) {
    await new Promise((r) => setTimeout(r, 5000));
    pushRes = await fetch(targetUrl, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(pushPayload),
    });
    pushText = await pushRes.text();
  }
  return new Response(pushText, { status: pushRes.status });
}
