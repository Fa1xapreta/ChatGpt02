#include "AutoFarmRoute.h"

#include <chrono>
#include <cmath>
#include <fstream>
#include <locale>
#include <map>
#include <new>
#include <sstream>
#include <string>
#include <vector>

struct Point {
    int32_t x, y, z;
};

enum class Activity { Off, Walking, Farming };

struct AutoFarmRoute {
    AutoFarmGame game;
    Activity activity = Activity::Off;
    std::vector<Point> points;
    std::size_t next = 0;
    std::chrono::steady_clock::time_point deadline;
};

static std::string trim(const std::string &line)
{
    const auto first = line.find_first_not_of(" \t\r");
    if (first == std::string::npos)
        return {};
    return line.substr(first, line.find_last_not_of(" \t\r") - first + 1);
}

static bool load_points(const char *path, std::vector<Point> &points)
{
    std::ifstream file(path);
    std::string line;
    bool in_route = false;
    std::map<std::string, std::string> values;
    bool first_line = true;
    while (std::getline(file, line)) {
        if (first_line && line.compare(0, 3, "\xEF\xBB\xBF") == 0)
            line.erase(0, 3);
        first_line = false;
        line = trim(line);
        if (line.empty() || line.front() == ';' || line.front() == '#')
            continue;
        if (line.front() == '[') {
            in_route = line == "[Route]";
            continue;
        }
        if (!in_route)
            continue;
        const auto equals = line.find('=');
        if (equals == std::string::npos ||
            !values.emplace(trim(line.substr(0, equals)), trim(line.substr(equals + 1))).second)
            return false;
    }
    if (!file.eof() || file.bad())
        return false;

    std::istringstream count_stream(values["PointCount"]);
    int count = 0;
    if (!(count_stream >> count) || !(count_stream >> std::ws).eof() ||
        count < 1 || count > 128 || values.size() != static_cast<std::size_t>(count + 1))
        return false;

    for (int i = 1; i <= count; ++i) {
        std::istringstream input(values["Point" + std::to_string(i)]);
        input.imbue(std::locale::classic());
        Point point{};
        char comma_xy, comma_yz;
        if (!(input >> point.x >> comma_xy >> point.y >> comma_yz >> point.z) ||
            comma_xy != ',' || comma_yz != ',' || !(input >> std::ws).eof())
            return false;
        points.push_back(point);
    }
    return true;
}

static AutoFarmRouteStatus move_next(AutoFarmRoute &route)
{
    const Point &point = route.points[route.next];
    if (!route.game.move(route.game.context, point.x, point.y, point.z))
        return AUTOFARM_ACTION_FAILED;
    route.activity = Activity::Walking;
    route.deadline = std::chrono::steady_clock::now() + std::chrono::seconds(60);
    return AUTOFARM_WALKING;
}

AutoFarmRoute *AutoFarmCreate(AutoFarmGame game)
{
    if (!game.move || !game.stop_move || !game.set_farm)
        return nullptr;
    return new (std::nothrow) AutoFarmRoute{game, Activity::Off, {}, 0, {}};
}

void AutoFarmDestroy(AutoFarmRoute *route)
{
    if (route)
        AutoFarmDisable(route);
    delete route;
}

AutoFarmRouteStatus AutoFarmEnable(AutoFarmRoute *route, const char *ini_path)
{
    if (!route || !ini_path)
        return AUTOFARM_INVALID_INI;
    if (route->activity != Activity::Off)
        return route->activity == Activity::Walking ? AUTOFARM_WALKING : AUTOFARM_FARMING;

    std::vector<Point> points;
    try {
        if (!load_points(ini_path, points))
            return AUTOFARM_INVALID_INI;
    } catch (...) {
        return AUTOFARM_ACTION_FAILED;
    }
    route->points.swap(points);
    route->next = 0;
    return move_next(*route);
}

AutoFarmRouteStatus AutoFarmDisable(AutoFarmRoute *route)
{
    if (!route)
        return AUTOFARM_ACTION_FAILED;
    const auto activity = route->activity;
    if (activity == Activity::Off)
        return AUTOFARM_OFF;

    const int stopped = activity == Activity::Walking
        ? route->game.stop_move(route->game.context)
        : route->game.set_farm(route->game.context, 0);
    if (!stopped)
        return AUTOFARM_ACTION_FAILED;
    route->activity = Activity::Off;
    return AUTOFARM_OFF;
}

AutoFarmRouteStatus AutoFarmUpdate(AutoFarmRoute *route, int32_t x, int32_t y, int32_t z)
{
    if (!route)
        return AUTOFARM_ACTION_FAILED;
    if (route->activity != Activity::Walking)
        return route->activity == Activity::Off ? AUTOFARM_OFF : AUTOFARM_FARMING;

    if (std::chrono::steady_clock::now() >= route->deadline) {
        AutoFarmDisable(route);
        return AUTOFARM_ACTION_FAILED;
    }

    const Point &target = route->points[route->next];
    const double dx = static_cast<double>(x) - target.x;
    const double dy = static_cast<double>(y) - target.y;
    const double dz = static_cast<double>(z) - target.z;
    if (std::hypot(dx, dy) > 32 || std::abs(dz) > 64)
        return AUTOFARM_WALKING;

    if (route->next + 1 < route->points.size()) {
        ++route->next;
        const auto result = move_next(*route);
        if (result == AUTOFARM_ACTION_FAILED) {
            --route->next;
            AutoFarmDisable(route);
        }
        return result;
    }

    if (AutoFarmDisable(route) != AUTOFARM_OFF ||
        !route->game.set_farm(route->game.context, 1))
        return AUTOFARM_ACTION_FAILED;
    route->activity = Activity::Farming;
    return AUTOFARM_FARMING;
}
