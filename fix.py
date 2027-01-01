import glob, re
for f in glob.glob("app/src/main/java/**/*.java", recursive=True):
open(f, "w").write(re.sub(r"(?<!\\)\\([sSdDwWbB().\[\]{}+*?^$|])", r"\\\\\1", open(f).read())
