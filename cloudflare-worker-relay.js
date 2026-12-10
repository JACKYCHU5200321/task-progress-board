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
 * - AI_MODEL                = deepseek-ai/DeepSeek-V4.1-Flash
 * - BARK_URL                = (可选) 你的 Bark 推送地址，如 https://api.day.app/你的Key
 * - BARK_ICON               = (可选) 推送弹窗图标 URL，如 https://你的前端域名/actiduo-icon.png
 * - QWEATHER_API_KEY        = (可选) 和风天气 API Key（用于内地城市精准天气）
 * - QWEATHER_API_HOST       = (可选) 和风天气专属 API Host（如 xxxx.re.qweatherapi.com）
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
    const { taskId, version, targetEpoch, targetUrl, payload, barkTitle, barkBody, barkUrl, barkIcon } = body;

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

    // 1. 已经到点（允许 30 秒误差）：确认有效后同时向微信（PushPlus）与 Bark 双通道发送
    if (remaining <= 30) {
      const results = [];
      let status = 200;

      if (targetUrl && payload) {
        const directRes = await fetch(targetUrl, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify(payload),
        });
        status = directRes.status;
        results.push(`wechat:${directRes.status}:${await directRes.text()}`);
      }

      const fallbackTitle = barkTitle || payload?.title || 'ActiDuo 任务提醒';
      const fallbackBody =
        barkBody ||
        String(payload?.content || payload?.desp || '')
          .replace(/<br\s*\/?>/gi, '\n')
          .replace(/<\/p>\s*<p>/gi, '\n')
          .replace(/<[^>]+>/g, '')
          .trim();
      const barkRes = await sendBark(env, fallbackTitle, fallbackBody, barkUrl, barkIcon);
      if (barkRes) {
        results.push(`bark:${barkRes.status}`);
        if (!targetUrl) status = barkRes.status;
      }

      if (env.UPSTASH_REDIS_REST_URL && env.UPSTASH_REDIS_REST_TOKEN && taskId) {
        const redisBase = env.UPSTASH_REDIS_REST_URL.replace(/\/$/, '');
        await fetch(`${redisBase}/del/actiduo:remind:${taskId}`, {
          method: 'POST',
          headers: { Authorization: `Bearer ${env.UPSTASH_REDIS_REST_TOKEN}` },
        });
      }
      return new Response(results.join(' | ') || 'ok', { status });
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

  const shanghaiDate = new Date(Date.now() + 8 * 3600 * 1000);
  const shanghaiNow = shanghaiDate.toISOString().slice(0, 16).replace('T', ' ');
  const shanghaiNowMs = shanghaiDate.getTime();
  const weekNames = ['周日', '周一', '周二', '周三', '周四', '周五', '周六'];
  const todayLabel = `${shanghaiNow} ${weekNames[shanghaiDate.getUTCDay()]}`;

  const city = (reqBody.city || env.BRIEFING_CITY || '').trim();
  const weatherSummary = await fetchWeatherSummary(city, env);

  let briefingText = `🌤️ 小猪主人早安！今天是 ${todayLabel}${weatherSummary ? `\n今日天气：${weatherSummary}` : ''}\n\n目前暂无待办任务，好好享受轻松自在的一天吧！`;

  if (tasks.length > 0) {
    const sortedTasks = [...tasks].sort((a, b) => (a.dueDate || '9999').localeCompare(b.dueDate || '9999'));
    const overdueLines = [];
    const inProgressLines = [];
    const soonLines = [];
    const laterLines = [];
    const sevenDaysMs = 7 * 24 * 3600 * 1000;

    const cnWeekdays = ['星期天', '星期一', '星期二', '星期三', '星期四', '星期五', '星期六'];
    for (const t of sortedTasks) {
      const proj = t.project || '未分类';
      const desc = t.description ? `（备注：${t.description}）` : '';
      const dueMs = t.dueDate ? Date.parse(`${t.dueDate}:00Z`) : null;
      let dueStr = '';
      if (t.dueDate && dueMs) {
        const dObj = new Date(dueMs);
        const [dPart, tPart] = t.dueDate.split('T');
        dueStr = `${dPart} ${cnWeekdays[dObj.getUTCDay()]} ${tPart || ''}`.trim();
      } else if (t.dueDate) {
        dueStr = t.dueDate.replace('T', ' ');
      }

      if (dueMs && dueMs < shanghaiNowMs) {
        const overdueHours = Math.max(1, Math.floor((shanghaiNowMs - dueMs) / 3600000));
        const tag = overdueHours >= 24 ? `已逾期${Math.floor(overdueHours / 24)}天` : `已逾期${overdueHours}小时`;
        overdueLines.push(`• ${t.title}（截止 ${dueStr}，${tag}）[项目:${proj}]${desc}`);
      } else if (t.status === 'IN_PROGRESS') {
        inProgressLines.push(`• ${t.title}${dueStr ? `（截止 ${dueStr}）` : ''}[项目:${proj}]${desc}`);
      } else if (dueMs && dueMs - shanghaiNowMs <= sevenDaysMs) {
        const daysLeft = Math.floor((dueMs - shanghaiNowMs) / (24 * 3600 * 1000));
        const leftTag = daysLeft <= 0 ? '今天到期' : daysLeft === 1 ? '明天到期' : `${daysLeft}天后到期`;
        soonLines.push(`• ${t.title}（截止 ${dueStr}，${leftTag}）[项目:${proj}]${desc}`);
      } else {
        laterLines.push(`• ${t.title}${dueStr ? `（截止 ${dueStr}）` : '（无截止时间）'}[项目:${proj}]${desc}`);
      }
    }

    const structured = [
      `当前北京时间：${todayLabel}`,
      weatherSummary ? `今日当地天气：${weatherSummary}` : '',
      `\n【已逾期任务（共${overdueLines.length}项）】\n${overdueLines.length ? overdueLines.join('\n') : '无'}`,
      `\n【进行中（共${inProgressLines.length}项）】\n${inProgressLines.length ? inProgressLines.join('\n') : '无'}`,
      `\n【7天内到期（共${soonLines.length}项）】\n${soonLines.length ? soonLines.join('\n') : '无'}`,
      `\n【远期与其他待办（共${laterLines.length}项）】\n${laterLines.length ? laterLines.join('\n') : '无'}`,
    ]
      .filter(Boolean)
      .join('\n');

    const cleanBullet = (line) => line.replace(/\[项目:[^\]]+\]/g, '').replace(/（备注：[^）]+）/g, '');
    const fallbackParts = [`🌤️ 小猪主人早安！今天是 ${todayLabel}`];
    if (weatherSummary) fallbackParts.push(`今日天气：${weatherSummary}`);
    fallbackParts.push('');
    fallbackParts.push(`⚠️ 已逾期：${overdueLines.length ? '\n' + overdueLines.map(cleanBullet).join('\n') : '暂无'}`);
    fallbackParts.push(`🔥 进行中：${inProgressLines.length ? '\n' + inProgressLines.map(cleanBullet).join('\n') : '暂无'}`);
    fallbackParts.push(`⏳ 7天内到期：${soonLines.length ? '\n' + soonLines.map(cleanBullet).join('\n') : '暂无'}`);
    fallbackParts.push(`🌱 远期与其他待办：${laterLines.length ? '\n' + laterLines.map(cleanBullet).join('\n') : '暂无'}`);
    fallbackParts.push(
      overdueLines.length
        ? '\n💡 管家今日建议：\n1. 今天优先收尾或清理已逾期事项。\n2. 再稳步推进进行中与近期任务。'
        : '\n💡 管家今日建议：\n1. 今天没有逾期压力，按节奏推进手头事项就好。\n2. 提前留意近期和远期重要节点。'
    );
    const fallbackMsg = fallbackParts.join('\n');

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
            model: env.AI_MODEL || 'deepseek-ai/DeepSeek-V4.1-Flash',
            temperature: 0.4,
            messages: [
              {
                role: 'system',
                content:
                  '你是 ActiDuo 贴心私人生活与工作管家，你的主人叫「小猪」（请自然亲切地称呼对方为「小猪主人」或「小猪」）。请严格按以下紧凑清爽模板生成「每日早安简报」（不要输出标题行，直接从问候开始）：\n\n🌤️ 小猪主人早安，新的一天也请好好照顾自己～（用类似这样温暖简短的1句早安问候，自然带上“小猪主人”或“小猪”）\n天气播报与穿衣/带伞小提醒（紧接在问候语下一行，中间不要空行；若无天气信息则省略）\n\n⚠️ 已逾期：暂无（若有逾期任务则换行用 • 列出并明确标出已逾期，绝不要说成“最近期”；若无直接写“暂无”，不要加多余废话）\n🔥 进行中：暂无（若有则换行用 • 列出；若无直接写“暂无”，与上一行之间不要空行）\n⏳ 7天内到期：暂无（若有则换行用 • 列出；若无直接写“暂无”，与上一行之间不要空行）\n🌱 远期与其他待办：\n• 任务标题（截止 YYYY-MM-DD 星期X HH:mm）\n\n💡 管家今日建议：\n1. 具体可执行建议1（可结合天气或任务备注）\n2. 具体可执行建议2\n\n严格排版要求：任务列表每条保持极简格式 `• 任务标题（截止 YYYY-MM-DD 星期X HH:mm）`（逾期可加 `，已逾期X天`），不要把备注和项目名堆砌在条目后面，不要写“提醒时间”；日期原样保留输入里的“YYYY-MM-DD 星期X HH:mm”；四个状态栏（⚠️/🔥/⏳/🌱）之间不要空行，仅在天气段之后和 💡 管家今日建议 之前各空1行；纯文本禁用 ** 或 #，220~320字。',
              },
              { role: 'user', content: structured },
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

  const title = '☀️ ActiDuo 今日管家早报';
  const targetUrl = reqBody.targetUrl || 'https://www.pushplus.plus/send';
  const wechatProvider = reqBody.wechatProvider || 'pushplus';
  const wechatChannel = reqBody.wechatChannel || 'clawbot';
  const wechatToken = reqBody.wechatToken || env.WECHAT_TOKEN || '';

  let pushOk = false;
  let pushText = 'skipped';
  let pushStatus = 200;

  if (wechatToken) {
    const pushPayload =
      wechatProvider === 'serverchan'
        ? { title, desp: briefingText }
        : {
            token: wechatToken,
            title,
            content: wechatChannel === 'wechat' ? briefingText.replace(/\n/g, '<br/>') : briefingText,
            channel: wechatChannel,
            template: wechatChannel === 'wechat' ? 'html' : 'txt',
          };

    let pushRes = await fetch(targetUrl, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(pushPayload),
    });
    pushStatus = pushRes.status;
    pushText = await pushRes.text();

    // 若恰好与同秒其他推送撞车触发频控（429 或 PushPlus 999），等待 5 秒后自动重试一次
    if (pushStatus === 429 || pushText.includes('"code":999')) {
      await new Promise((r) => setTimeout(r, 5000));
      pushRes = await fetch(targetUrl, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(pushPayload),
      });
      pushStatus = pushRes.status;
      pushText = await pushRes.text();
    }
    pushOk = pushStatus >= 200 && pushStatus < 300;
  }

  // 同时推送到 Bark（若已配置 BARK_URL）
  const barkRes = await sendBark(env, title, briefingText, reqBody.barkUrl, reqBody.barkIcon);
  const barkOk = Boolean(barkRes && barkRes.status >= 200 && barkRes.status < 300);

  if (!wechatToken && !barkRes) {
    return new Response('Missing wechatToken and BARK_URL', { status: 400 });
  }

  // 只要任一通道发送成功就返回 200，避免 QStash 误判失败而重复重试导致微信连发多条
  const finalStatus = pushOk || barkOk ? 200 : pushStatus;
  return new Response(`wechat:${pushText} | bark:${barkRes ? barkRes.status : 'skipped'}`, { status: finalStatus });
}

/**
 * 通过 Bark 发送 iOS 原生推送（支持自定义 ActiDuo 图标与分组）
 */
async function sendBark(env, title, body, fallbackUrl, fallbackIcon) {
  const url = (env.BARK_URL || fallbackUrl || '').trim().replace(/\/+$/, '');
  if (!url) return null;
  const icon = (env.BARK_ICON || fallbackIcon || '').trim();
  const payload = {
    title: title || 'ActiDuo 提醒',
    body: body || '',
    group: 'ActiDuo',
  };
  if (icon) {
    payload.icon = icon;
  }
  try {
    return await fetch(url, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    });
  } catch {
    return null;
  }
}

/**
 * 三级智能天气查询：
 * 1. 香港 / Hong Kong / HK -> 香港天文台（HKO）官方免费开放 API
 * 2. 配置了 QWEATHER_API_KEY -> 和风天气（中国气象局数据）
 * 3. 兜底 -> 优化版 Open-Meteo（附预计降水量 mm）
 */
async function fetchWeatherSummary(city, env = {}) {
  if (!city) return '';
  const trimmed = city.trim();
  const lower = trimmed.toLowerCase();

  // 1. 香港直连香港天文台官方 API（免 Key、最权威；严格匹配当日日期，避免 fnd 滚动成明天）
  if (lower === '香港' || lower === 'hong kong' || lower === 'hongkong' || lower === 'hk') {
    try {
      const shDate = new Date(Date.now() + 8 * 3600 * 1000);
      const todayYmd = shDate.toISOString().slice(0, 10).replace(/-/g, '');
      const [flwRes, rhrRes, fndRes] = await Promise.all([
        fetch('https://data.weather.gov.hk/weatherAPI/opendata/weather.php?dataType=flw&lang=sc').catch(() => null),
        fetch('https://data.weather.gov.hk/weatherAPI/opendata/weather.php?dataType=rhrread&lang=sc').catch(() => null),
        fetch('https://data.weather.gov.hk/weatherAPI/opendata/weather.php?dataType=fnd&lang=sc').catch(() => null),
      ]);

      const flw = flwRes && flwRes.ok ? await flwRes.json() : null;
      const rhr = rhrRes && rhrRes.ok ? await rhrRes.json() : null;
      const fnd = fndRes && fndRes.ok ? await fndRes.json() : null;

      const flwDesc = flw?.forecastDesc?.trim() || '';
      const hkoTempItem = rhr?.temperature?.data?.find((d) => d.place === '香港天文台');
      const currentTemp = hkoTempItem?.value;
      const todayFnd = Array.isArray(fnd?.weatherForecast)
        ? fnd.weatherForecast.find((d) => d.forecastDate === todayYmd)
        : null;
      const tMin = todayFnd?.forecastMintemp?.value;
      const tMax = todayFnd?.forecastMaxtemp?.value;

      if (flwDesc || tMax != null || currentTemp != null) {
        const parts = ['香港（香港天文台官方今日预报）'];
        if (currentTemp != null) parts.push(`当前实况 ${currentTemp}°C`);
        if (tMin != null && tMax != null) parts.push(`今日气温 ${tMin}°C ~ ${tMax}°C`);
        if (flwDesc) parts.push(flwDesc);
        else if (todayFnd?.forecastWeather) parts.push(todayFnd.forecastWeather);
        if (todayFnd?.PSR) parts.push(`降雨概率：${todayFnd.PSR}`);
        return parts.join('，');
      }
    } catch {
      // 失败则继续降级
    }
  }

  // 2. 和风天气（若配置了 QWEATHER_API_KEY）
  const qwKey = (env.QWEATHER_API_KEY || '').trim();
  if (qwKey) {
    try {
      const customHost = (env.QWEATHER_API_HOST || '')
        .trim()
        .replace(/^https?:\/\//, '')
        .replace(/\/+$/, '');
      const geoBase = customHost
        ? `https://${customHost}/geo/v2/city/lookup`
        : 'https://geoapi.qweather.com/v2/city/lookup';
      const weatherBase = customHost
        ? `https://${customHost}/v7/weather`
        : 'https://devapi.qweather.com/v7/weather';

      const geoRes = await fetch(`${geoBase}?location=${encodeURIComponent(trimmed)}&number=1`, {
        headers: { 'X-QW-Api-Key': qwKey },
      });
      if (geoRes.ok) {
        const geo = await geoRes.json();
        const loc = geo?.location?.[0];
        if (loc?.id) {
          const dRes = await fetch(`${weatherBase}/3d?location=${loc.id}`, {
            headers: { 'X-QW-Api-Key': qwKey },
          });
          if (dRes.ok) {
            const dData = await dRes.json();
            const day0 = dData?.daily?.[0];
            if (day0?.tempMin != null && day0?.tempMax != null) {
              const desc =
                day0.textDay && day0.textNight && day0.textDay !== day0.textNight
                  ? `白天${day0.textDay}、夜间${day0.textNight}`
                  : day0.textDay || '未知';
              const precipPart = day0.precip && day0.precip !== '0.0' ? `，预计降水量 ${day0.precip}mm` : '';
              return `${loc.name || trimmed}（和风天气），${desc}，${day0.tempMin}°C ~ ${day0.tempMax}°C${precipPart}`;
            }
          }
        }
      }
    } catch {
      // 失败则降级 Open-Meteo
    }
  }

  // 3. Open-Meteo 兜底（含预计降水量 mm）
  try {
    const geoRes = await fetch(
      `https://geocoding-api.open-meteo.com/v1/search?name=${encodeURIComponent(trimmed)}&count=1&language=zh`
    );
    if (!geoRes.ok) return '';
    const geo = await geoRes.json();
    const loc = geo?.results?.[0];
    if (!loc) return '';

    const wRes = await fetch(
      `https://api.open-meteo.com/v1/forecast?latitude=${loc.latitude}&longitude=${loc.longitude}&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max,precipitation_sum&timezone=Asia%2FShanghai&forecast_days=1`
    );
    if (!wRes.ok) return '';
    const w = await wRes.json();
    const code = w?.daily?.weather_code?.[0] ?? 0;
    const tMax = w?.daily?.temperature_2m_max?.[0];
    const tMin = w?.daily?.temperature_2m_min?.[0];
    const rain = w?.daily?.precipitation_probability_max?.[0];
    const precipSum = w?.daily?.precipitation_sum?.[0];
    if (tMax == null || tMin == null) return '';

    const desc =
      code === 0
        ? '晴朗'
        : code <= 3
          ? '多云'
          : code <= 48
            ? '有雾'
            : code <= 57
              ? '毛毛雨'
              : code <= 67
                ? '降雨'
                : code <= 77
                  ? '降雪'
                  : code <= 82
                    ? '阵雨'
                    : code >= 95
                      ? '雷阵雨'
                      : '阴天';
    return `${trimmed}，${desc}，${tMin}°C ~ ${tMax}°C${rain != null ? `，降水概率 ${rain}%` : ''}${precipSum != null ? `，预计降水量 ${precipSum}mm` : ''}`;
  } catch {
    return '';
  }
}
