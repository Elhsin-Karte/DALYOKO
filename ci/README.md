# CI 工作流模板（`ci/android-ci.yml`）

`ci/android-ci.yml` 是完整的 GitHub Actions 工作流定义（`build-and-test`：JVM 单测、Lint、Debug/Release 构建；`instrumented-core`：标签或手动触发时在隔离测试包上跑核心迁移/备份/预算仪器测试）。

## 如何启用

GitHub 规定：通过 Git Database API / Git 推送 `.github/workflows/` 下的文件时，凭据必须带有 `workflow` scope。当前推送所用 token 只有 `repo` scope（缺少 `workflow`），GitHub 会对写入 `.github/workflows/` 的树对象返回 404。为保证提交 SHA 字节一致并保留完整工作流文件，这里把同一份 YAML 放在 `ci/` 目录。

启用方式（任选其一，在仓库根目录执行）：

```powershell
# 方式 1：本地有带 workflow scope 的凭据时直接移动并推送
mkdir -Force .github/workflows
Copy-Item ci/android-ci.yml .github/workflows/android-ci.yml
git add .github/workflows/android-ci.yml
git commit -m "ci: activate Android CI workflow"
git push origin main
```

```bash
# 方式 2（macOS/Linux bash）：
mkdir -p .github/workflows
cp ci/android-ci.yml .github/workflows/android-ci.yml
git add .github/workflows/android-ci.yml
git commit -m "ci: activate Android CI workflow"
git push origin main
```

若通过浏览器操作，也可直接在 GitHub 网页 `Actions -> New workflow -> Set up a workflow yourself` 粘贴 `ci/android-ci.yml` 的内容提交（网页 OAuth 会话自带 `workflow` 权限）。
