import os
from typing import List


class Notebook(Base):
    """A notebook."""

    counter = 0

    def __init__(self, name):
        self.name = name
        self.items = []

    @property
    def size(self):
        return len(self.items)

    async def fetch(self, url,
                    timeout=3):
        if not url:
            return None
        for item in self.items:
            print(item)
        while True:
            break
        return url

    class Inner:
        def method(self):
            pass


def top(level: int) -> int:
    x = level * 2
    return x


async def runner():
    await top(1)

if __name__ == "__main__":
    top(3)
