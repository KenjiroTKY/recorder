# CLAUDE.md

このリポジトリで作業する際の補足メモ。

## 環境・運用に関するメモ

- **リモートブランチ（ref）の削除はできない**: Claude Code のリモート実行環境では、組織のイーグレスポリシーにより、git のブランチ削除 push（`git push origin --delete <branch>` / `git push origin :<branch>`）が **HTTP 403** で拒否される。GitHub MCP にもブランチ削除ツールは無い。マージ後に不要になったブランチの削除は、GitHub の UI から手動で行うか、リポジトリ設定の「Automatically delete head branches」を有効化して自動削除に任せること。ポリシー拒否（403）は再試行・迂回せず、そのままユーザーへ報告する。
