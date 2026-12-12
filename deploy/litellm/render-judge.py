"""从默认网关配置生成离线评测配置，仅输出环境变量引用。"""
from pathlib import Path

base = Path(__file__).with_name("config.yaml").read_text(encoding="utf-8")
marker = "model_list:\n"
if base.count(marker) != 1 or "model_name: judge-openai" in base:
    raise SystemExit("Expected one model_list and no existing judge-openai route")
print(base.replace(marker, marker + """  - model_name: judge-openai
    litellm_params:
      model: os.environ/OPENAI_JUDGE_MODEL
      api_key: os.environ/OPENAI_API_KEY
"""), end="")
