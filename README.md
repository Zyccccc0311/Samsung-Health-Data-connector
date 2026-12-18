# SamsungHealthBridge（Samsung Health → Health Connect 手动同步桥接工具）

纯本地运行的个人 Android 应用，用于通过 **Samsung Health Data SDK 1.1.0** 手动读取三星健康中所有可开放的健康指标，并以幂等去重方式写入 **Android Health Connect**，方便 **Muse** 等应用直接从 Health Connect 抓取完整数据。

---

## 已打通的 15 类同步指标

| # | 类别 | Samsung Health 数据源 | Health Connect 目标 Record | 说明 |
|---|------|----------------------|----------------------------|------|
| 1 | **步数（按小时）** | `StepsType.TOTAL`（小时分桶） | `StepsRecord` | 保留小时级粒度 |
| 2 | **日常活动汇总** | `ActivitySummaryType`（日级） | `ActiveCaloriesBurnedRecord` / `TotalCaloriesBurnedRecord` / `DistanceRecord` | 活动消耗、总消耗、总距离 |
| 3 | **心率** | `DataTypes.HEART_RATE`（含 `SERIES_DATA`） | `HeartRateRecord` | 保留连续高频采样点 |
| 4 | **静息心率（推算）** | 睡眠期心率第 10 百分位估算 | `RestingHeartRateRecord` | 弥补三星 SDK 未直接开放 RHR 的缺口（可单独开关） |
| 5 | **睡眠与分期** | `DataTypes.SLEEP`（清醒/浅睡/深睡/REM） | `SleepSessionRecord` | 自动裁剪并去重叠，符合 HC 严格校验 |
| 6 | **血氧 SpO2** | `DataTypes.BLOOD_OXYGEN` + 睡眠关联血氧 | `OxygenSaturationRecord` | 自动合并夜间连续睡眠血氧 |
| 7 | **皮肤温度** | `DataTypes.SKIN_TEMPERATURE` + 睡眠关联皮温 | `SkinTemperatureRecord` | 三星原生常缺；以窗口均值为 baseline + 逐点 delta 保留绝对温度 |
| 8 | **体温** | `DataTypes.BODY_TEMPERATURE` | `BodyTemperatureRecord` | 摄氏度 |
| 9 | **身体成分** | `DataTypes.BODY_COMPOSITION` | `WeightRecord` / `HeightRecord` / `BodyFatRecord` / `LeanBodyMassRecord` / `BodyWaterMassRecord` / `BasalMetabolicRateRecord` | 1 次 BIA 测量拆分为最多 6 种标准 HC 记录 |
| 10 | **血压** | `DataTypes.BLOOD_PRESSURE` | `BloodPressureRecord` | 收缩压 / 舒张压 (mmHg) |
| 11 | **血糖** | `DataTypes.BLOOD_GLUCOSE`（含 CGM `SERIES_DATA`） | `BloodGlucoseRecord` | mmol/L + 餐前餐后 + 采血来源 |
| 12 | **爬楼层数** | `DataTypes.FLOORS_CLIMBED` | `FloorsClimbedRecord` | 三星原生常缺 |
| 13 | **运动与进阶数据** | `DataTypes.EXERCISE` + `EXERCISE_LOCATION` | `ExerciseSessionRecord`（含 `ExerciseRoute`）+ `TotalCaloriesBurnedRecord` + `DistanceRecord` + `Vo2MaxRecord` + `ElevationGainedRecord` + `SpeedRecord` + `PowerRecord` | 覆盖 80+ 种三星运动类型及 GPS 轨迹、VO2Max、爬升、速度与功率 |
| 14 | **饮水量** | `DataTypes.WATER_INTAKE` | `HydrationRecord` | 毫升 |
| 15 | **饮食与营养素** | `DataTypes.NUTRITION` | `NutritionRecord` | 热量、三大营养素、饱和/反式/多不饱和/单不饱和脂肪、纤维、糖、胆固醇、钠、钾 |

> **三星 SDK 源头未开放的指标**：HRV（心率变异性）与呼吸率目前均未在 Samsung Health Data SDK 1.1.0 中暴露，因此无法通过任何本地 SDK 读取。

---

## 构建与安装步骤

1. **确认 SDK 文件已就位**
   `app/libs/samsung-health-data-api-1.1.0-b358f7bf60e47cf2ca1c4aab4ae1df3b.aar` 已自动放入工程中，无需手动修改 Gradle。
2. **用 Android Studio 打开工程**
   - 直接在 Android Studio 中 **File → Open** 选择 `E:\Android\SamsungHealthBridge`。
   - 等待 Gradle Sync 完成（需要 JDK 17、Android SDK Platform 35）。
   - *说明*：由于本机命令行未检测到已配置的 JDK / Android SDK，请使用 Android Studio 一键构建与安装；若你本机将 Android Studio 装在其他盘符，也可直接在其 Terminal 中执行构建。
3. **真机运行（不支持模拟器）**
   - Samsung Health Data SDK 不支持 Android 模拟器，请通过 USB / 无线调试连接三星或已装 Samsung Health（≥ 6.30.2）的 Android 10+ 真机并点击 **Run** 安装。

---

## 手机端使用流程

1. **确认 Samsung Health 已开启开发者读取模式**
   Samsung Health → 设置 → 关于 Samsung Health → 连点版本号 10 次 → 进入 **Developer mode (Samsung Health Data SDK)** → 开启 **Developer mode for Data Read**。
2. **双端授权**
   - 打开本 App（**SH → Health Connect**）。
   - 先选择预设（「全选（全量接管）」或「仅原生缺失项」）。
   - 点击 **「授权三星」** 授予 Samsung Health 只读权限。
   - 点击 **「授权 HC」** 授予 Health Connect 写入权限。
3. **手动同步**
   - 选择时间范围（今天 / 近 7 天 / 近 30 天 / 近 90 天 / 近 180 天）。
   - 点击底部 **「立即同步所选指标到 Health Connect」**。
   - 每条记录均带固定 `clientRecordId`，重复同步会自动更新/去重，不会产生重复数据。
4. **避免与三星原生同步重复**
   - 若你使用 **「全选（全量接管）」** 模式，建议点 App 右上角「设置」进入 Health Connect，关闭 **Samsung Health 的写入权限**，只保留本 App 写入，这样 Muse 读到的数据最干净且无双份记录。
   - 若保留 Samsung Health 原生同步，直接点 **「仅原生缺失项」** 即可。
