# 浏览与同步性能记录

- 浏览内容构建仅在内容流有订阅者时运行；停止订阅后清空缓存，重新进入时重新查询，避免使用离屏期间过期的快照。
- 目录缩略图和筛选计数在数据库侧聚合：每个直接子目录最多返回九个缩略图 ID 和一条计数，保留旧查询顺序、READY、筛选及目录边界。查询仍须扫描后代，返回量有界不代表数据库耗时减少。
- 连续拖选在指针仍位于同一项目时跳过重复范围计算。
- 同步下载进度帧复用未变化的已完成路径快照；修改路径集合后下次重建，旧帧保持不可变。
- 回归数据包含 10,000 条后代和 10,000 条已完成路径；浏览和搜索的播放队列在后台构建，并在结果发布前检查快照是否仍有效。

## 目录聚合测量

在 Linux x86-64、Intel Core Ultra 7 270K Plus、Python 3.13.5 的内存 SQLite 3.46.1 上，构造 100 个直接子目录、每个目录 100 个 READY 视频，共 10,000 行；使用真实新旧 SQL，ALL / OFF 筛选，预热 1 次后取 6 次中位数，计时包含执行和取回两条查询。旧查询返回 10,000 + 10,000 行，中位 13.24 ms；新查询返回 900 + 100 行，中位 59.47 ms。返回行数降低 95%，但该环境中 SQL 查询耗时约为旧版 4.5 倍。测量时没有运行 Gradle 构建，但并非隔离的设备基准，也不包含 Room 对象映射、UI 构建或 Android 设备表现；不能据此断言端到端更快。


### 后缀判断优化复测

同一机器和 SQLite 版本，以下脚本重建 100 个目录各 100 条 `.mp4` READY 视频，根目录 ALL / OFF，预热一次后取 9 次中位数，计时含查询及取回。旧查询 13.36 ms（10,000 + 10,000 行）；原聚合 53.65 ms；仅替换后缀判断 27.12 ms；再对 OFF 星级短路 20.89 ms（聚合均返回 900 + 100 行）。本轮原聚合由当前 SQL 将后缀表达式和短路顺序还原生成。优化相对本轮原聚合减少约 61% 耗时，仍比旧查询慢约 56%；减少返回量未消除窗口排序和两次查询的目录扫描成本。该内存测试不包含 Room 映射、UI、设备 I/O 或 Android 实测，文件名、筛选和目录分布都会影响结果。

按扩展名长度比较末尾 3、4、5 个字符，保留 ASCII 大小写折叠和 Kelvin 符号兼容；OFF 时无需计算媒体类型做星级比较。目录集合仍独立扫描，以保持 parentPath 与 relativePath 不一致时的既有语义。数据库 schema 未变。

在仓库根目录执行以下脚本复现（读取当前 DAO 的 SQL；`baseline` 通过替换表达式恢复优化前的查询）：

```python
import sqlite3, re, time, statistics, pathlib, platform
s=pathlib.Path('app/src/main/java/cn/vectory/syncplayer/data/local/dao/VideoItemDao.kt').read_text()
def raw(n): return re.search(r'private val '+n+r' = """(.*?)"""',s,re.S).group(1)
def annotated(n): return re.search(r'@Query\("""((?:(?!""").)*?)"""\)\s*suspend fun '+n+r'\(',s,re.S).group(1).replace(':folderPath','?1')
optimized=[raw('FOLDER_MOSAIC_SQL'),raw('FOLDER_COUNTS_SQL')]
ext='mp4 mkv webm mov m4v ts avi flv wmv 3gp mpeg mpg jpg jpeg png webp gif heic heif bmp'.split()
old_expr='('+' OR '.join("lower(replace(vi.fileName, 'K', 'K')) LIKE '%."+x+"'" for x in ext)+')'
pat=r"\(lower\(replace\(substr\(vi\.fileName, -4\).*?= '\.ts'\)"
suffix=[x.replace("?3 = 'OFF' OR NOT media","NOT media OR ?3 = 'OFF'") for x in optimized]
baseline=[re.sub(pat,lambda _:old_expr,x,flags=re.S) for x in suffix]
assert all(a != b for a,b in zip(baseline,optimized))
legacy=[annotated('getDescendantVideoStats'),annotated('getDescendantFilterStats')]
c=sqlite3.connect(':memory:')
c.executescript("CREATE TABLE video_item(id INTEGER PRIMARY KEY,relativePath TEXT,parentPath TEXT,fileName TEXT,mediaType TEXT,star INTEGER,audioGainDb REAL,storageState TEXT); CREATE INDEX idx_parent ON video_item(parentPath); CREATE VIEW ready_media AS SELECT * FROM video_item WHERE storageState='READY'; CREATE TABLE playback_record(videoItemId INTEGER PRIMARY KEY,position INTEGER,duration INTEGER,isCompleted INTEGER,isTrashed INTEGER);")
c.executemany('INSERT INTO video_item VALUES (?,?,?,?,?,?,NULL,?)',[(i+1,f'folder{i//100:03}/video{i%100:03}.mp4',f'folder{i//100:03}',f'video{i%100:03}.mp4','VIDEO',0,'READY') for i in range(10000)])
def run(qs,params):
 def once(): return [list(c.execute(q,p)) for q,p in zip(qs,params)]
 rows=once(); times=[]
 for _ in range(9):
  start=time.perf_counter();once();times.append((time.perf_counter()-start)*1000)
 return rows, statistics.median(times)
print('Python',platform.python_version(),'SQLite',sqlite3.sqlite_version)
for name,qs,params in [('legacy',legacy,[('',),('',)]),('baseline',baseline,[('',),('','ALL','OFF',0)]),('suffix',suffix,[('',),('','ALL','OFF',0)]),('optimized',optimized,[('',),('','ALL','OFF',0)])]:
 rows,ms=run(qs,params); print(name, list(map(len,rows)),round(ms,2),'ms')
```
