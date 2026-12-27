<?php

namespace Notes;

class Notebook extends Base implements Runnable
{
    private $items = [];

    public function __construct($name)
    {
        $this->name = $name;
    }

    public static function create($name)
    {
        if ($name) {
            return new self($name);
        }
        foreach ($this->items as $item) {
            echo $item;
        }
    }

    final protected function helper(): int
    {
        return 1;
    }
}

interface Listener
{
    public function changed($what);
}

function top($level)
{
    return $level * 2;
}

abstract class Shape {}
