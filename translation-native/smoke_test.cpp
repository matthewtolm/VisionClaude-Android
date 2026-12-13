// Host/emulator smoke test using the same Bergamot calls as bergamot_jni.cpp.
// Usage: vc-bergamot-smoke <config.yml> [<pivot-second-config.yml>] < sentences.txt
// Prints one translation per input line with its wall-clock time.
#include <chrono>
#include <cstdio>
#include <fstream>
#include <iostream>
#include <memory>
#include <sstream>
#include <string>
#include <vector>

#include "common/logging.h"
#include "translator/parser.h"
#include "translator/response.h"
#include "translator/response_options.h"
#include "translator/service.h"
#include "translator/translation_model.h"

using namespace marian::bergamot;

static std::shared_ptr<TranslationModel> load(const char *path) {
  std::ifstream in(path);
  std::stringstream yaml;
  yaml << in.rdbuf();
  auto options = parseOptionsFromString(yaml.str(), /*validate=*/false);
  return std::make_shared<TranslationModel>(options, /*replicas=*/1);
}

int main(int argc, char **argv) {
  if (argc < 2) {
    std::cerr << "usage: " << argv[0] << " config.yml [second.yml] < input\n";
    return 2;
  }
  marian::setThrowExceptionOnAbort(true);
  using clock = std::chrono::steady_clock;
  BlockingService::Config config;
  config.logger.level = "off";
  BlockingService service(config);
  auto t0 = clock::now();
  auto first = load(argv[1]);
  auto second = argc > 2 ? load(argv[2]) : nullptr;
  auto loadMs = std::chrono::duration_cast<std::chrono::milliseconds>(clock::now() - t0).count();
  std::cout << "load_ms\t" << loadMs << "\n";
  std::string line;
  while (std::getline(std::cin, line)) {
    if (line.empty()) continue;
    auto start = clock::now();
    std::vector<std::string> sources{line};
    std::vector<ResponseOptions> options(1);
    auto responses = second ? service.pivotMultiple(first, second, std::move(sources), options)
                            : service.translateMultiple(first, std::move(sources), options);
    auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(clock::now() - start).count();
    std::cout << ms << " ms\t" << line << "\t=>\t" << responses.front().target.text << "\n";
  }
  std::ifstream status("/proc/self/status");
  for (std::string row; std::getline(status, row);) {
    if (row.rfind("VmHWM", 0) == 0) std::cout << row << "\n";  // peak resident memory
  }
  return 0;
}
