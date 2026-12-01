#include "t9_correction_core.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <unordered_map>

namespace rime {

namespace {

struct GridPos {
  int col;
  int row;
};

// 下标 0..7 对应数字 '2'..'9'
constexpr std::array<GridPos, 8> kGridPos = {{
    {1, 0},  // 2
    {2, 0},  // 3
    {0, 1},  // 4
    {1, 1},  // 5
    {2, 1},  // 6
    {0, 2},  // 7
    {1, 2},  // 8
    {2, 2},  // 9
}};

inline int DigitIdx(char d) {
  return (d >= '2' && d <= '9') ? (d - '2') : -1;
}

const std::array<std::vector<char>, 8>& BuildNeighborTable() {
  static const std::array<std::vector<char>, 8> table = []() {
    std::array<std::vector<char>, 8> t;
    for (int i = 0; i < 8; ++i) {
      for (int j = 0; j < 8; ++j) {
        if (i == j) continue;
        const int dc = std::abs(kGridPos[j].col - kGridPos[i].col);
        const int dr = std::abs(kGridPos[j].row - kGridPos[i].row);
        if (dc <= 1 && dr <= 1) {
          t[i].push_back(static_cast<char>('2' + j));
        }
      }
    }
    return t;
  }();
  return table;
}

}  // namespace

T9KeyDelta T9DeltaOf(char from_digit, char to_digit) {
  const int fi = DigitIdx(from_digit);
  const int ti = DigitIdx(to_digit);
  if (fi < 0 || ti < 0) return {};
  return T9KeyDelta{
      static_cast<float>(kGridPos[ti].col - kGridPos[fi].col),
      static_cast<float>(kGridPos[ti].row - kGridPos[fi].row),
  };
}

T9TapDir T9DirOf(char from_digit, char to_digit) {
  const int fi = DigitIdx(from_digit);
  const int ti = DigitIdx(to_digit);
  if (fi < 0 || ti < 0 || fi == ti) return T9TapDir::kSame;
  const int dc = std::abs(kGridPos[ti].col - kGridPos[fi].col);
  const int dr = std::abs(kGridPos[ti].row - kGridPos[fi].row);
  if (dr == 0) return T9TapDir::kHoriz;
  if (dc == 0) return T9TapDir::kVert;
  return T9TapDir::kDiag;
}

const std::vector<char>& T9NeighborsOf(char digit) {
  static const std::vector<char> kEmpty;
  const int idx = DigitIdx(digit);
  if (idx < 0) return kEmpty;
  return BuildNeighborTable()[idx];
}

int T9DamerauLevenshtein(const std::string& a, const std::string& b) {
  const size_t n = a.size();
  const size_t m = b.size();
  if (n == 0) return static_cast<int>(m);
  if (m == 0) return static_cast<int>(n);

  std::vector<std::vector<int>> dp(n + 1, std::vector<int>(m + 1, 0));
  for (size_t i = 0; i <= n; ++i) dp[i][0] = static_cast<int>(i);
  for (size_t j = 0; j <= m; ++j) dp[0][j] = static_cast<int>(j);

  for (size_t i = 1; i <= n; ++i) {
    for (size_t j = 1; j <= m; ++j) {
      const int cost = (a[i - 1] == b[j - 1]) ? 0 : 1;
      int best = std::min({
          dp[i - 1][j] + 1,
          dp[i][j - 1] + 1,
          dp[i - 1][j - 1] + cost,
      });
      if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) {
        best = std::min(best, dp[i - 2][j - 2] + 1);
      }
      dp[i][j] = best;
    }
  }
  return dp[n][m];
}

std::vector<T9CorrectionHit> RankT9Corrections(
    const std::string& code,
    const std::vector<T9TapInfo>& taps,
    const T9CorrectionConfig& config,
    const std::function<T9CodeEval(const std::string&)>& eval_fn) {
  std::vector<T9CorrectionHit> hits;
  if (!eval_fn) return hits;
  const int L = static_cast<int>(code.size());
  if (L < config.min_code_length || L > config.max_code_length) return hits;
  if (static_cast<int>(taps.size()) != L) return hits;
  for (int i = 0; i < L; ++i) {
    if (!IsT9LetterDigit(code[i])) return hits;
  }

  const float sx = (config.sigma_x > 0.02f) ? config.sigma_x : 0.28f;
  const float sy = (config.sigma_y > 0.02f) ? config.sigma_y : 0.24f;
  const float inv_sxx = 1.0f / (sx * sx);
  const float inv_syy = 1.0f / (sy * sy);

  std::unordered_map<std::string, T9CodeEval> memo;
  auto eval = [&](const std::string& c) -> T9CodeEval {
    auto it = memo.find(c);
    if (it == memo.end()) {
      it = memo.emplace(c, eval_fn(c)).first;
    }
    return it->second;
  };

  const T9CodeEval base = eval(code);
  const bool dead_or_fragment = !base.has_entry;
  const float margin_eff = dead_or_fragment ? config.margin_dead : config.margin_word;
  const float proj_thr =
      (base.state == T9CodeState::kEmpty)
          ? config.min_frac_empty
          : (base.state == T9CodeState::kFragment ? config.min_frac_fragment
                                                  : config.min_frac_word);

  auto dir_prior_of = [&](T9TapDir d) -> float {
    switch (d) {
      case T9TapDir::kHoriz: return config.dir_prior_h;
      case T9TapDir::kVert:  return config.dir_prior_v;
      case T9TapDir::kDiag:  return config.dir_prior_d;
      default:               return 0.0f;
    }
  };

  auto geo_at = [&](int pos, char intended) -> float {
    const float ox = taps[pos].has_offset ? taps[pos].off_x : 0.0f;
    const float oy = taps[pos].has_offset ? taps[pos].off_y : 0.0f;
    const T9KeyDelta d = T9DeltaOf(code[pos], intended);
    const float rx = d.dx - ox;
    const float ry = d.dy - oy;
    return -0.5f * (rx * rx * inv_sxx + ry * ry * inv_syy);
  };

  for (int i = 0; i < L; ++i) {
    const char pressed = code[i];
    const auto& nbs = T9NeighborsOf(pressed);
    const float base_geo_i = geo_at(i, pressed);
    for (char nb : nbs) {
      const T9KeyDelta d = T9DeltaOf(pressed, nb);
      float proj = 0.0f;
      if (taps[i].has_offset) {
        const float ax = d.dx * inv_sxx;
        const float ay = d.dy * inv_syy;
        const float denom = d.dx * ax + d.dy * ay;
        proj = denom > 1e-6f
                   ? (taps[i].off_x * ax + taps[i].off_y * ay) / denom
                   : 0.0f;
        if (proj < proj_thr) continue;
      } else if (!dead_or_fragment) {
        // 无真实落点坐标且原串已有完整词条时，不做盲猜替换（防误纠）
        continue;
      }

      std::string cand_code = code;
      cand_code[i] = nb;
      const T9CodeEval cand_ev = eval(cand_code);
      if (!cand_ev.has_entry) continue;  // 修正码本身必须能出完整整词

      const float geo_gain = geo_at(i, nb) - base_geo_i;
      const T9TapDir dir = T9DirOf(pressed, nb);
      const float gain = geo_gain +
                         config.lambda * (cand_ev.lang_weight - base.lang_weight) +
                         dir_prior_of(dir);
      if (gain >= margin_eff) {
        T9CorrectionHit hit;
        hit.code = std::move(cand_code);
        hit.gain = gain;
        hit.geo_gain = geo_gain;
        hit.proj = proj;
        hit.diff_pos = i;
        hit.dir = dir;
        hit.promote_to_top = dead_or_fragment;
        hits.push_back(std::move(hit));
      }
    }
  }

  std::sort(hits.begin(), hits.end(), [](const T9CorrectionHit& a, const T9CorrectionHit& b) {
    if (a.gain != b.gain) return a.gain > b.gain;
    return a.code < b.code;
  });
  if (config.max_candidates > 0 &&
      static_cast<int>(hits.size()) > config.max_candidates) {
    hits.resize(static_cast<size_t>(config.max_candidates));
  }
  return hits;
}

}  // namespace rime
