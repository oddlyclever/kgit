#include <vector>
#include "notes.h"

namespace notes {

class Notebook : public Base {
public:
    Notebook(const std::string &name);
    ~Notebook();
    int size() const;

private:
    std::vector<std::string> items;
};

Notebook::Notebook(const std::string &name)
    : Base(name)
{
    items.reserve(3);
}

int Notebook::size() const
{
    if (items.empty()) {
        return 0;
    }
    for (auto &item : items) {
        print(item);
    }
    return items.size();
}

static int helper(int a, int b) {
    return a + b;
}

struct Point {
    int x;
    int y;
};

template <typename T>
T maximum(T a, T b)
{
    return a > b ? a : b;
}

enum Kind { A, B };

void (*callback)(int) = nullptr;

int main(int argc, char **argv)
{
    while (true) {
        break;
    }
    return 0;
}

}  // namespace notes
