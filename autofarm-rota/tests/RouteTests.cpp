#include "../AutoFarmRoute.h"

#include <array>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <memory>
#include <vector>

struct Game {
    std::vector<std::array<int32_t, 3>> destinations;
    std::vector<int> farm;
    int stops = 0;
    bool allow_stop = true;
};

static void check(bool condition, const char *step)
{
    if (!condition) {
        std::fprintf(stderr, "FALHOU: %s\n", step);
        std::exit(1);
    }
    std::printf("OK: %s\n", step);
}

int main(int argc, char **argv)
{
    if (argc != 3)
        return 2;

    Game game;
    const AutoFarmGame callbacks{
        &game,
        [](void *context, int32_t x, int32_t y, int32_t z) {
            static_cast<Game *>(context)->destinations.push_back({x, y, z});
            return 1;
        },
        [](void *context) {
            auto &state = *static_cast<Game *>(context);
            ++state.stops;
            return static_cast<int>(state.allow_stop);
        },
        [](void *context, int enabled) {
            static_cast<Game *>(context)->farm.push_back(enabled);
            return 1;
        }
    };
    const std::unique_ptr<AutoFarmRoute, decltype(&AutoFarmDestroy)> route(
        AutoFarmCreate(callbacks), AutoFarmDestroy);
    check(route != nullptr, "Inicialização");
    auto *state = route.get();

    check(AutoFarmEnable(state, argv[1]) == AUTOFARM_WALKING &&
          game.destinations == std::vector<std::array<int32_t, 3>>{{90888, 147352, -3516}},
          "Ligar lê PROJECT.ini e solicita o primeiro destino");
    check(AutoFarmUpdate(state, 90760, 145864, -3479) == AUTOFARM_WALKING &&
          game.destinations.size() == 1 && game.farm.empty(),
          "Chegar fora de ordem não inicia o farm");
    check(AutoFarmUpdate(state, 90888, 147352, -3516) == AUTOFARM_WALKING &&
          AutoFarmUpdate(state, 90888, 146536, -3521) == AUTOFARM_WALKING &&
          game.destinations == std::vector<std::array<int32_t, 3>>{
              {90888, 147352, -3516}, {90888, 146536, -3521}, {90760, 145864, -3479}} &&
          game.farm.empty(), "Os três destinos são solicitados em ordem");
    check(AutoFarmUpdate(state, 90760, 145864, -3479) == AUTOFARM_FARMING &&
          AutoFarmUpdate(state, 90760, 145864, -3479) == AUTOFARM_FARMING &&
          game.farm == std::vector<int>{1}, "Chegar ao último ponto inicia o farm uma vez");
    check(AutoFarmDisable(state) == AUTOFARM_OFF &&
          game.farm == std::vector<int>{1, 0}, "Desligar encerra o farm");

    check(AutoFarmEnable(state, argv[1]) == AUTOFARM_WALKING, "A rota pode ser reiniciada");
    game.allow_stop = false;
    check(AutoFarmDisable(state) == AUTOFARM_ACTION_FAILED,
          "Uma falha ao parar o movimento pode ser reportada");
    game.allow_stop = true;
    check(AutoFarmDisable(state) == AUTOFARM_OFF &&
          AutoFarmUpdate(state, 90888, 147352, -3516) == AUTOFARM_OFF &&
          game.stops == 3, "Desligar durante o percurso cancela o movimento");

    const auto moves = game.destinations.size();
    std::ofstream(argv[2]) << "[Route]\nPointCount=1\nPoint1=10,inválido,30\n";
    check(AutoFarmEnable(state, argv[2]) == AUTOFARM_INVALID_INI &&
          game.destinations.size() == moves, "INI inválido não inicia movimento");
    std::ofstream(argv[2], std::ios::binary) << "\xEF\xBB\xBF[Route]\nPointCount=1\nPoint1=10,20,30\n";
    check(AutoFarmEnable(state, argv[2]) == AUTOFARM_WALKING &&
          game.destinations.back() == std::array<int32_t, 3>{10, 20, 30},
          "Ligar relê a rota editada, incluindo INI UTF-8 com BOM");
}
