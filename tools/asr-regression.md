# 本地转写配对回归

复制[清单示例](asr-regression.example.json)到仓库外。音频、人工稿、RTTM、运行结果和模型路径相对清单解析。两组使用同一份音频和16kHz原始采样坐标。来源提交、设备、运行时和真实任务配置由运行者填写。

```powershell
python tools/asr-regression.py C:/local-eval/manifest.json C:/local-eval/report
```

每组读取各场的`result.json`，包含正式文件入口输出的`speaker_turn_transcripts`。提供`run.json`和`model-metrics.json`时，报告实际计时、实时率和模型调用次数。PSS、温升与首字时延应由真机运行器采集并写入`run.json`。

要从同一份清单启动本地运行器，可在对照组下添加`argv`参数数组，再加`--execute`。命令参数可引用`{case}`、`{arm}`、`{input}`和`{output}`，运行器负责调用应用实际入口并在输出目录写入上述文件。对照组省略`results`时，使用报告目录下的`组名/场次`目录。仅对自己信任的清单使用此选项。

首次冻结实验可加`--fingerprint`生成源音、标注及模型文件的SHA-256。同一物理路径在一次运行中读取一次。重读已有结果时可直接沿用已冻结的清单，无需再次计算。

人物时长按人工RTTM与有字行相交计算。默认每组固定一套使整场独说重合最大的一对一映射。如有独立确认的ID对照，可在场次中提供`identity_mappings`，按组名指定映射。只有运行器另外给出实际分人的`tracks.rttm`时才报告标准DER及其漏检、误报和混淆分项。有字行上的「多人重叠」只计显示状态。

人工稿提前截止时填写`reference_text_end_sample`。跨过截止点的输出区间整段排除，报告相应数量。真实重叠可能影响按时间顺序计算的CER，需结合逐段结果解释。
