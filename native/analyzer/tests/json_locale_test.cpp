// Regression test: analysis JSON must use '.' decimals under any LC_NUMERIC.
// Built and run by .github/workflows/check.yml (Native JSON locale step).
#include <clocale>
#include <cstdio>
#include <string>

#include "../jni/analysis_jni.cpp"

int main(int argc, char** argv) {
  const char* name = argc > 1 ? argv[1] : "de_DE.UTF-8";
  if (std::setlocale(LC_NUMERIC, name) == nullptr) {
    std::fprintf(stderr, "locale %s is not installed\n", name);
    return 2;
  }
  std::string out;
  AppendDoubles(out, {0.5, -1.25, 3.0});
  if (out != "[0.5,-1.25,3]") {
    std::fprintf(stderr, "expected [0.5,-1.25,3], got %s\n", out.c_str());
    return 1;
  }
  return 0;
}
