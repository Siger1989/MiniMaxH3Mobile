# 🎬 MiniMax-H3 手机直连生视频（Google AI Ultra 专享）

无需每次登录，点开 App 就能直连 Colab 生视频并保存到手机相册。

---

## 第一步：安装手机 App（只需 1 次）

将电脑生成的安装包传到手机安装：
- 安装包路径：[MiniMaxH3-v1.0.0-release.apk](file:///D:/日常/MiniMaxH3Mobile/output-apk/MiniMaxH3-v1.0.0-release.apk)

---

## 第二步：把服务端笔记本上传到 Google Colab（只需 1 次）

1. 在手机或电脑浏览器打开 Google Colab：https://colab.research.google.com/
2. 选择 **上传笔记本**，上传文件：[minimax_h3_colab_server.ipynb](file:///D:/日常/MiniMaxH3Mobile/colab/minimax_h3_colab_server.ipynb)
3. 点击右上角 **运行时 -> 更改运行时类型**，选 **A100 GPU** 或 **H100 GPU** 并保存。
4. **强烈建议**：把浏览器里这个 Colab 笔记本的网址复制下来，打开手机上的 **「H3生视频」** App -> 点右上角 **「⚙️ 设置」** -> 粘贴到 **「你的 Colab 笔记本链接」** 并保存。  
   以后点 App 右上角 **「⚡ 开Colab」** 就能直达这页！

---

## 第三步：日常使用流程（每次只需 2 分钟启动，接下来可用一整天）

1. 打开 **「H3生视频」** App，点右上角 **「⚡ 开Colab」**。
2. 在 Colab 页面点 **「代码执行程序 -> 全部运行」**（首次需约 2 分钟拉取模型）。
3. 滑到最下面输出卡片，点一下蓝色按钮 **「🚀 点击这里一键连回 H3生视频 App」**（或在电脑打开时用手机复制口令切回 App）。
4. 切回 App 等顶部状态变成 **`🟢 在线就绪`**，输入提示词（可选首尾帧照片），点 **「✨ 开始生成视频」**。
5. 生成完成后会自动在 App 内带声音播放，点绿色按钮 **「📥 保存到手机相册」** 即可存进 `Movies/MiniMaxH3`！

---

## 小贴士
- **算力省着用**：Colab 每次开机最多连续跑 24 小时，但 A100/H100 会持续消耗计算单元（CU），用完记得在 Colab 点「断开连接并删除运行时」。
- **固定隧道（进阶可选）**：如果你有 Cloudflare 域名并创建了 Named Tunnel Token，填在 Colab 第 1 格的 `CLOUDFLARE_TUNNEL_TOKEN` 和 `FIXED_PUBLIC_URL` 后，**以后每次点完“全部运行”连蓝色链接都不用点**，App 会自己连上！
- **默认访问密码**：`h3-8888`（可在 Colab 第 1 格 `ACCESS_PIN` 与 App「⚙️ 设置」里自由修改）。
