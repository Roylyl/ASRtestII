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

## 严格验收

加`--strict`检查运行凭据。多条WAV一起导入时，通过场次的零起始`result_index`从应用输出的`results`选取同一条录音。阶段耗时、活动/声纹统计和实际应用配置直接从该导出的JSON读取。

锁定清单时，在对照组`metadata`中填写`source_revision`、实际`execution_config`和`model_sha256`。若由`models`文件路径提供模型锁定，验收时同时加`--fingerprint`。在场次填写`pcm_view_sha256`和`samples`，也可填写`raw_pcm_sha256`。如实验有意改变预处理，可按组在`pcm_view_sha256_by_arm`分别锁定视图，设置`same_pcm_required`为`false`并保留实际配对视图差异。

每组运行器写出`run-evidence.json`，记录该次执行实际使用的`source_revision`、`execution_config`、`model_sha256`、`pcm_view_sha256`、`sample_count`、`manifest_sha256`及`asr_decode_calls`。实际主ASR调用也可取自`model-metrics.json`。文件运行器可通过`argv`的`{manifest_sha256}`获取本次清单指纹。应在实际执行时捕获PCM、模型和配置，避免把期望值照抄为实测凭据。可追加`token_regions`，每项提供原区间`start_sample`、`end_sample`、`text`、`tokens`和`timestamps`。

报告分别给出`verified`、`unverified`或`mismatch`。缺凭据或原始解码计划的旧报告仍可用于诊断，退出码为1。证据冲突时跳过该场评分，退出码为2。默认两组使用同一人工覆盖区间。用`evaluation_range`锁定采样起止。有输出区间跨过人工稿边界时，严格模式保留原因，暂停给出该场CER。

## 安卓文件实测

使用`Build-Apk.ps1 -InternalProbe -BuildRoot <仓库外构建目录> -OutputApk <仓库外内测APK>`构建带探针的内测包。安装到空闲内测设备后，使用`android-file-probe.py`提交本地WAV或ZIP。它会用预先冻结的`--manifest-sha256`启动一条新任务，保存原始结果、实际模型凭据及运行前后设备采样。多WAV用`--index`指明当前计分条目，配对清单的`result_index`必须对应。没有连接设备时只产生`device_not_available`记录。

分别使用`--fresh-quality-vad`、`--embedding-cache`或`--antialias`做单变量对照。`asr`调用数以完成解码的区间为单位，`asr_native_steps`是实际原生解码步数。`embedding`计独立提取器调用，`vad_input_frames`计送入原生VAD的帧。`quality_vad_loads`和`quality_vad_checks`分别记录质检加载和完成次数。设备内存及温度采样是运行前后快照。锁屏录音、通知停止和系统强杀恢复须在真机录音流程单独验收。
