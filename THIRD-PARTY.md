# 第三方代码与许可

## Carpet（fabric-carpet）

- 上游：https://github.com/gnembon/fabric-carpet
- 许可：**MIT License**，Copyright (c) 2020 gnembon
- 本项目移植了它的「假人（`/player` / CommandPlayer）」实现思路与部分结构与算法，涉及（参考时对应的上游文件）：
  - `carpet/patches/EntityPlayerMPFake.java` → 本项目的 `FakePlayer`
  - `carpet/patches/FakeClientConnection.java` → 本项目的 `FakeConnection`
  - `carpet/patches/NetHandlerPlayServerFake.java` → 「异步传送 + 重置位置」的处理
  - `carpet/commands/PlayerCommand.java` → 本项目的 `/bot` 命令树与权限/校验语义
  - `carpet/helpers/EntityPlayerActionPack.java` → 动作包（含手写挖矿状态机）

本项目依照 LGPL-3.0 授权，见 [LICENSE](LICENSE)。本插件独立运行在 Canvas 服务端，与 Carpet 和 Fabric 的作者无隶属关系。

## Gugle Carpet Addition

背包和末影箱交互、按钮布局与自动补货功能参考了 [Gu-ZT/gugle-carpet-addition](https://github.com/Gu-ZT/gugle-carpet-addition) 的设计。参考版本的模组元数据标明作者为 Gugle，许可证为 MIT。本仓库不分发原模组。

## Fabric Carpet 的许可正文

MIT License

Copyright (c) 2020 gnembon

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
