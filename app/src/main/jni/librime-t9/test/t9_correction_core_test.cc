#include <gtest/gtest.h>
#include "t9_correction_core.h"

#include <algorithm>

using namespace rime;

TEST(T9CorrectionCoreTest, GridNeighborsAndDirections) {
  const auto& nb5 = T9NeighborsOf('5');
  EXPECT_EQ(nb5.size(), 7u);
  EXPECT_EQ(std::find(nb5.begin(), nb5.end(), '1'), nb5.end());

  const auto& nb9 = T9NeighborsOf('9');
  EXPECT_EQ(nb9.size(), 3u);

  EXPECT_EQ(T9DirOf('5', '6'), T9TapDir::kHoriz);
  EXPECT_EQ(T9DirOf('5', '2'), T9TapDir::kVert);
  EXPECT_EQ(T9DirOf('5', '9'), T9TapDir::kDiag);

  auto d = T9DeltaOf('3', '6');
  EXPECT_FLOAT_EQ(d.dx, 0.0f);
  EXPECT_FLOAT_EQ(d.dy, 1.0f);
}

TEST(T9CorrectionCoreTest, DamerauLevenshteinHandlesSwapInsertDeleteSub) {
  EXPECT_EQ(T9DamerauLevenshtein("743636", "743663"), 1);  // 相邻交换
  EXPECT_EQ(T9DamerauLevenshtein("74363", "743663"), 1);   // 漏按 1 位
  EXPECT_EQ(T9DamerauLevenshtein("54684263", "5468426"), 1); // 多按 1 位
  EXPECT_EQ(T9DamerauLevenshtein("5468423", "5468426"), 1);  // 替换 1 位
  EXPECT_GT(T9DamerauLevenshtein("23456", "98765"), 2);      // 无关改打
}

TEST(T9CorrectionCoreTest, FragmentDeadEndPromotesToTopAndNoBlindEditDistance) {
  // 物理邻键按偏（5468423 最后一位 3 压下边缘朝向 6）→ 救出 5468426
  std::string input = "5468423";
  std::vector<T9TapInfo> taps;
  for (char c : input) taps.push_back(T9TapInfo{c, 0.0f, 0.0f, true});
  taps.back().off_y = 0.35f;

  T9CorrectionConfig cfg;
  auto hits = RankT9Corrections(input, taps, cfg, [&](const std::string& c) -> T9CodeEval {
    if (c == "5468423") return {T9CodeState::kFragment, -6.0f, false};
    if (c == "5468426") return {T9CodeState::kWord, 12.0f, true};
    return {T9CodeState::kEmpty, -30.0f, false};
  });

  ASSERT_FALSE(hits.empty());
  EXPECT_EQ(hits.front().code, "5468426");
  EXPECT_TRUE(hits.front().promote_to_top);

  // 验证已精简通用盲补：74363 不再盲目插 6 变成 743663（交由个人错题本自学习）
  std::string short_in = "74363";
  std::vector<T9TapInfo> short_taps;
  for (char c : short_in) short_taps.push_back(T9TapInfo{c, 0.0f, 0.0f, true});
  auto blind_hits = RankT9Corrections(short_in, short_taps, cfg, [&](const std::string& c) -> T9CodeEval {
    if (c == "74363") return {T9CodeState::kFragment, -6.0f, false};
    if (c == "743663") return {T9CodeState::kWord, 12.0f, true};
    return {T9CodeState::kEmpty, -30.0f, false};
  });
  EXPECT_TRUE(blind_hits.empty());
}

TEST(T9CorrectionCoreTest, ExistingWordRequiresStrongEdgeOffsetAndDoesNotPromote) {
  std::string input = "64426";
  std::vector<T9TapInfo> taps;
  for (char c : input) taps.push_back(T9TapInfo{c, 0.0f, 0.0f, true});

  T9CorrectionConfig cfg;
  auto eval_fn = [&](const std::string& c) -> T9CodeEval {
    if (c == "64426") return {T9CodeState::kWord, 8.0f, true};
    if (c == "64423") return {T9CodeState::kWord, 14.0f, true};
    return {T9CodeState::kEmpty, -30.0f, false};
  };

  EXPECT_TRUE(RankT9Corrections(input, taps, cfg, eval_fn).empty());

  taps.back().off_y = -0.46f;
  auto hits_edge = RankT9Corrections(input, taps, cfg, eval_fn);
  ASSERT_FALSE(hits_edge.empty());
  EXPECT_EQ(hits_edge.front().code, "64423");
  EXPECT_FALSE(hits_edge.front().promote_to_top);
}
