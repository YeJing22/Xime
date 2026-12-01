// 九键（T9）邻键物理误触纠错纯算法核心（零 RIME 依赖，可独立单测）。
//
// 双轨纠错设计中的【轨道 1：即时物理层】：
//   · 砍掉通用盲目增删/颠倒（避免在九键稠密编码空间与合法词撞车），
//     个人习惯性漏按/颠倒/口音交由【轨道 2：个人错题本自学习】精准承担；
//   · 空间模型：3×3 网格，'1' 为分词键不参与字母纠错，字母键 '2'..'9' 的网格坐标：
//       2=(1,0)  3=(2,0)
//       4=(0,1)  5=(1,1)  6=(2,1)
//       7=(0,2)  8=(1,2)  9=(2,2)
//   · 几何得分：各向异性高斯核 + 三档 Mahalanobis 方向投影门。
#ifndef RIME_T9_CORRECTION_CORE_H_
#define RIME_T9_CORRECTION_CORE_H_

#include <functional>
#include <string>
#include <vector>

namespace rime {

// 一次九键数字按键的几何落点（键宽/键高归一化单位，中心=0，边缘=±0.5）
struct T9TapInfo {
  char digit = 0;        // '2'..'9'
  float off_x = 0.0f;    // (localX - bw/2) / bw（已完成端上个人偏移去偏）
  float off_y = 0.0f;    // (localY - bh/2) / bh
  bool has_offset = false;
};

enum class T9TapDir { kSame = 0, kHoriz = 1, kVert = 2, kDiag = 3 };

struct T9KeyDelta {
  float dx = 0.0f;  // 意图键心 - 按下键心（键宽单位）
  float dy = 0.0f;  // 意图键心 - 按下键心（键高单位）
};

enum class T9CodeState {
  kEmpty = 0,     // 音节图无法切分
  kFragment = 1,  // 可切分但无完整词条（碎单字/前缀）
  kWord = 2,      // 有完整词条（词典或用户词典）
};

struct T9CodeEval {
  T9CodeState state = T9CodeState::kEmpty;
  float lang_weight = -30.0f;  // 近似 ln(词频)，无整词时取前缀/空码哨兵值
  bool has_entry = false;
};

struct T9CorrectionConfig {
  int min_code_length = 2;
  int max_code_length = 12;
  int max_candidates = 3;

  float lambda = 1.0f;          // 语言项权重
  float margin_word = 1.5f;     // 原串有完整整词时的最小增益（nats）
  float margin_dead = 0.0f;     // 原串无完整整词（碎字/死路）时的最小增益（nats）

  // 九键宽按键默认信道宽度（键宽/键高单位）；端上自校准（MAD）有效时会覆盖
  float sigma_x = 0.28f;
  float sigma_y = 0.24f;

  // 九键 3×3 网格方向先验
  float dir_prior_h = 0.0f;
  float dir_prior_v = -0.6f;
  float dir_prior_d = -1.4f;

  // 三档方向性投影门（Mahalanobis 归一化投影比例，0=原键心，1=邻键心）
  float min_frac_empty = 0.0f;     // 空码死路：不卡死几何门
  float min_frac_fragment = 0.12f; // 碎单字/无整词：宽松救场
  float min_frac_word = 0.35f;     // 已有整词：严格要求压近邻键交界边缘，防误纠
};

struct T9CorrectionHit {
  std::string code;          // 修正后的数字串
  float gain = 0.0f;         // 相对原串的总增益（nats）
  float geo_gain = 0.0f;     // 几何项增益
  float proj = 0.0f;         // 沿邻键方向的投影比例
  int diff_pos = -1;         // 替换的位置下标
  T9TapDir dir = T9TapDir::kSame;
  bool promote_to_top = false;  // true = 原串无整词，允许顶到首选救场
};

// 合法九键字母数字判定（'2'..'9'）
inline bool IsT9LetterDigit(char c) {
  return c >= '2' && c <= '9';
}

// 网格位移与方向（from/to ∈ '2'..'9'）
T9KeyDelta T9DeltaOf(char from_digit, char to_digit);
T9TapDir T9DirOf(char from_digit, char to_digit);

// 返回 digit（'2'..'9'）在 3×3 网格中的全部有效字母邻键（上下左右 + 斜向）
const std::vector<char>& T9NeighborsOf(char digit);

// Damerau-Levenshtein 编辑距离（含替换、插入、删除、相邻两位交换），
// 用于个人错题本自学习校验（判断放弃的错码与重打正确码是否同源）。
int T9DamerauLevenshtein(const std::string& a, const std::string& b);

// 纯函数排序：给定原数字串、对齐的触点序列、参数与词典评估回调，
// 输出按 gain 降序排列的物理邻键纠错命中列表（至多 config.max_candidates 条）。
std::vector<T9CorrectionHit> RankT9Corrections(
    const std::string& code,
    const std::vector<T9TapInfo>& taps,
    const T9CorrectionConfig& config,
    const std::function<T9CodeEval(const std::string&)>& eval_fn);

}  // namespace rime

#endif  // RIME_T9_CORRECTION_CORE_H_
